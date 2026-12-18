"""Gravacao automatica (mesma logica do AutoRecorder.kt). Conectado ao adaptador, fica de vigia mesmo com a
central sem responder. A sessao comeca quando a central responde, quando o usuario marca uma partida (mesmo sem
ECU) ou quando o ATRV mostra queda de tensao tipica do motor de partida; os ultimos segundos da vigia entram no
inicio (pre-roll). Sessoes seguidas formam uma cadeia, com o intervalo sem gravacao explicitado. Somente leitura."""
import os
import time
from dataclasses import dataclass

from . import obd, retention
from .crank import ADAPTER_COLUMN, CrankCapture, CrankTiming, columns
from .discovery import SLOT_CRANK, SLOT_FULL, Capabilities
from .elm import QueryStatus
from .obd import fmt
from .session import csv_line, iso


@dataclass
class AutoSettings:
    retention_days: int = 7
    max_bytes: int = 500 * 1024 * 1024
    idle_retry_ms: int = 60_000
    fast_retry_ms: int = 10_000           # logo depois de perder o adaptador, tenta mais vezes
    fast_retry_window_ms: int = 5 * 60_000
    ecu_poll_ms: int = 2_000              # vigia sem gravacao: 0100 + ATRV
    close_after_silence_ms: int = 30 * 60_000
    max_segment_ms: int = 2 * 3600_000
    pre_roll_ms: int = 60_000
    crank_drop_v: float = 1.0             # queda do ATRV em relacao ao repouso = motor de partida girando
    mark_valid_ms: int = 5 * 60_000       # marcacao sem adaptador vale para a gravacao que comecar ate esse tempo


STARTED, ENDED, ARMED = "STARTED", "ENDED", "ARMED"


class AutoRecorder:
    def __init__(self, connect, store, cache, settings, is_enabled, sleep=None, status=lambda s: None,
                 meta=lambda: {}, timing=None, on_report=lambda s, r: None, on_cycle=lambda s: None, clock=time.monotonic_ns):
        self.connect = connect
        self.store = store
        self.cache = cache
        self.settings = settings
        self.is_enabled = is_enabled
        self.sleep = sleep or (lambda ms: time.sleep(ms / 1000))
        self.status = status
        self.meta = meta
        self.timing = timing or (lambda cfg: CrankTiming(silent_poll_ms=250, silent_poll_slow_ms=1000,
                                                         close_after_silence_ms=cfg.close_after_silence_ms,
                                                         max_segment_ms=cfg.max_segment_ms))
        self.on_report = on_report
        self.on_cycle = on_cycle
        self.clock = clock
        self.current = None
        self.last = None
        self.armed_at = None
        self.chain = None
        self.segment = 0
        self.last_end = None
        self.last_id = None
        self.lost_adapter_at = None
        self.ring = []   # (ns, wall_ms, q0100, qatrv, volts)

    def mark(self):
        """Liga/desliga a tentativa; sem gravacao, arma uma (abre a proxima sessao) e registra em marcas.csv."""
        s = self.current
        if s is not None:
            aid = s.toggle_attempt()
            return (STARTED, aid) if aid else (ENDED, s.last_attempt.id if s.last_attempt else "?")
        self.armed_at = self.clock()
        try:
            os.makedirs(self.store.root, exist_ok=True)
            path = os.path.join(self.store.root, "marcas.csv")
            new = not os.path.exists(path)
            with open(path, "a", encoding="utf-8", newline="") as f:
                if new:
                    f.write(csv_line(["hora", "evento", "detalhes"]) + "\n")
                f.write(csv_line([iso(int(time.time() * 1000)), "MARK_WITHOUT_RECORDING",
                                  "partida marcada sem gravação em andamento; abre a próxima sessão"]) + "\n")
        except OSError:
            pass
        return ARMED, None

    def set_outcome(self, attempt, outcome):
        s = self.current if self.current and any(w.id == attempt for w in self.current.attempt_windows()) else self.last
        if s:
            s.set_outcome(attempt, outcome)

    def _pause(self, ms):
        left = ms
        while left > 0 and self.is_enabled():
            s = min(left, 500)
            self.sleep(s)
            left -= s

    def prune(self):
        s = self.settings()
        keep = [self.current.dir] if self.current else []
        r = retention.prune(self.store.root, s.retention_days, s.max_bytes, keep=keep)
        if r.over_limit:
            self.status("Limite de espaço passado por gravações protegidas (tentativas sem pegar, incompletas): exporte e apague manualmente")
        return r

    def _connect(self):
        try:
            return self.connect()
        except Exception:
            return None

    def run_loop(self):
        while self.is_enabled():
            try:
                self.prune()
            except Exception:
                pass
            cfg = self.settings()
            self.status("Procurando o adaptador...")
            elm = self._connect()
            if elm is None:
                fast = self.lost_adapter_at is not None and (self.clock() - self.lost_adapter_at) // 1_000_000 < cfg.fast_retry_window_ms
                wait = cfg.fast_retry_ms if fast else cfg.idle_retry_ms
                self.status(f"Adaptador fora de alcance; nova tentativa em {wait // 1000} s")
                self._pause(wait)
                continue
            while self.is_enabled():
                reason = self._watch(elm, cfg)
                if reason is None:
                    break
                self.status(f"Gravando ({reason})")
                try:
                    report = self.record(elm, cfg, reason)
                except Exception as e:
                    self.status(f"Erro na gravação: {e}")
                    report = None
                if report is None or not report.complete:
                    break
            self.lost_adapter_at = self.clock()
            try:
                elm.close()
            except Exception:
                pass
        self.status("Desligado")

    def _watch(self, elm, cfg):
        """Vigia sem gravacao: 0100 + ATRV a cada ecu_poll_ms, guardando os ultimos pre_roll_ms. Devolve o motivo
        para gravar, ou None se o adaptador caiu ou o modo foi desligado."""
        self.status("Adaptador conectado; vigiando (central sem responder ainda)")
        while self.is_enabled():
            if self.armed_at is not None:
                if (self.clock() - self.armed_at) // 1_000_000 <= cfg.mark_valid_ms:
                    return "partida marcada pelo usuário"
                self.armed_at = None
            q = elm.request("0100", 1000)
            if q.status == QueryStatus.TRANSPORT_ERROR:
                return None
            vq, v = elm.adapter_voltage()
            if vq.status == QueryStatus.TRANSPORT_ERROR:
                return None
            vals = sorted(w[4] for w in self.ring if w[4] is not None)
            rest = vals[len(vals) // 2] if vals else None
            self.ring.append((self.clock(), int(time.time() * 1000), q, vq, v))
            while self.ring and (self.clock() - self.ring[0][0]) // 1_000_000 > cfg.pre_roll_ms:
                self.ring.pop(0)
            if q.ok and any(len(d) >= 6 and d[0] == 0x41 and d[1] == 0x00 for d in q.responses.values()):
                return "central respondeu"
            if v is not None and rest is not None and v <= rest - cfg.crank_drop_v:
                return f"queda de tensão no ATRV ({fmt(rest)} -> {fmt(v)} V): possível partida"
            if v is not None and rest is not None and rest < 13.0 and v >= 13.3:
                return f"tensão de carga no ATRV ({fmt(v)} V): motor provavelmente funcionando"
            self._pause(cfg.ecu_poll_ms)
        return None

    def record(self, elm, cfg=None, reason="central respondeu"):
        cfg = cfg or self.settings()
        full = self.cache.get(elm.protocol, SLOT_FULL, elm.ecu_signature)
        caps = full or self.cache.get(elm.protocol, SLOT_CRANK, elm.ecu_signature) or Capabilities.minimal(elm.protocol)
        profile = "completo" if full else ("partida" if caps.saved_at else "mínimo (faça a varredura completa)")
        if elm.is_can11 and caps.dids:
            obd.select_renault(elm)
        now = self.clock()
        gap_ms = (now - self.last_end) // 1_000_000 if self.last_end is not None else None
        if self.chain is None or gap_ms is None or gap_ms > 3 * 3600_000:
            self.chain, self.segment = None, 0
        self.segment += 1
        meta = dict(self.meta())
        meta.update(perfil=profile, capacidades=caps.saved_at, protocol=elm.protocol, ecu=elm.ecu_signature,
                    adapter=elm.id_text or "", inicio_motivo=reason)
        if caps.vin:
            meta["vin"] = caps.vin
        s = self.store.start("auto", columns(caps, full is not None), meta)
        if self.chain is None:
            self.chain = s.id
        extra = {"cadeia": self.chain, "segmento": str(self.segment)}
        if self.last_id:
            extra["sessao_anterior"] = self.last_id
        if gap_ms is not None:
            extra["intervalo_desde_anterior_s"] = str(gap_ms // 1000)
        s.put_meta(extra)
        s.event("PROFILE", f"Gravação automática ({reason}), perfil {profile}; DIDs {' '.join(caps.dids)}")
        if gap_ms is not None:
            s.event("GAP", f"{gap_ms // 1000} s sem gravação desde {self.last_id}: o que aconteceu nesse intervalo "
                           "(sem Bluetooth, adaptador dormindo ou carro desligado) não foi registrado")
        self._write_pre_roll(s)
        if self.armed_at is not None:
            ago = (now - self.armed_at) // 1_000_000 // 1000
            self.armed_at = None
            s.toggle_attempt()
            s.event("ATTEMPT_MARKED_EARLY", f"marcada {ago} s antes do início da gravação")
        self.current = s
        try:
            report = CrankCapture(elm, s, caps, self.timing(cfg), reconnect=self.connect, sleep=self.sleep,
                                  full=full is not None, dtc_snapshots=True).run(self.is_enabled, self.on_cycle)
        finally:
            self.current = None
            self.last = s
            self.last_end = self.clock()
            self.last_id = s.id
        self.on_report(s, report)
        try:
            self.prune()
        except Exception:
            pass
        return report

    def _write_pre_roll(self, s):
        if not self.ring:
            return
        now = self.clock()
        base = s.elapsed_ms()
        for ns, wall, q, vq, v in self.ring:
            ms = base - (now - ns) // 1_000_000
            s.sample("ecu_0100", "", q.status, None, q, attempt=None, quality="PRE_ROLL", wall_ms=wall, ms=ms)
            s.sample(ADAPTER_COLUMN.id, "V", vq.status, v, vq, attempt=None, quality="PRE_ROLL", wall_ms=wall, ms=ms)
        s.event("PRE_ROLL", f"{len(self.ring)} leituras da vigia (0100 + ATRV) dos últimos "
                            f"{(now - self.ring[0][0]) // 1_000_000 // 1000} s antes da gravação")
        self.ring = []
