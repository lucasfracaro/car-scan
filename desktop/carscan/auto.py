"""Gravacao automatica (mesma logica do AutoRecorder.kt). Conectado ao adaptador, fica de vigia mesmo com a
central sem responder. A sessao comeca quando a central responde, quando o usuario marca uma partida (mesmo sem
ECU) ou quando o ATRV mostra queda de tensao tipica do motor de partida; os ultimos segundos da vigia entram no
inicio (pre-roll). Sessoes seguidas formam uma cadeia, com o intervalo sem gravacao explicitado. Somente leitura."""
import os
import threading
import time
from dataclasses import dataclass

from . import obd, retention, spin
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


class _PreMark:
    """Marcacao feita sem gravacao em andamento; a aberta inicia a proxima sessao ja com a tentativa aberta."""

    def __init__(self, key, ns, wall_ms):
        self.key, self.ns, self.wall_ms = key, ns, wall_ms
        self.end_ns = self.end_wall_ms = None
        self.session = self.attempt = self.outcome = None


class AutoRecorder:
    def __init__(self, connect, store, cache, settings, is_enabled, sleep=None, status=lambda s: None,
                 meta=lambda: {}, timing=None, on_report=lambda s, r: None, on_cycle=lambda s: None, clock=time.monotonic_ns,
                 good_start=None):
        self.connect = connect
        self.good_start = good_start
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
        self.pre_marks = []
        self.recent = {}     # sessoes recentes (atual e ultimas fechadas), para o resultado chegar a certa
        self.identity = []   # mudancas de protocolo/identificacao vistas na vigia, para a proxima sessao
        self.last_elm = None
        self._lock = threading.RLock()
        self.chain = None
        self.segment = 0
        self.last_end = None
        self.last_id = None
        self.lost_adapter_at = None
        self.ring = []   # (ns, wall_ms, q0100, qatrv, volts)

    def mark(self):
        """Liga/desliga a tentativa. Devolve (tipo, nome curto, chave); a chave identifica a tentativa em todas as
        gravacoes ("<sessao>/T1", ou "marca-<hora>" antes de a gravacao abrir) e e o que set_outcome recebe. Sem
        gravacao, o primeiro toque arma (abre a proxima sessao) e o segundo encerra a janela marcada."""
        with self._lock:
            s = self.current
            if s is not None:
                aid = s.toggle_attempt()
                if aid:
                    return STARTED, aid, f"{s.id}/{aid}"
                last = s.last_attempt.id if s.last_attempt else "?"
                return ENDED, last, f"{s.id}/{last}"
            wall = int(time.time() * 1000)
            for m in reversed(self.pre_marks):
                if m.end_ns is None and m.session is None:
                    m.end_ns, m.end_wall_ms = self.clock(), wall
                    self._journal("MARK_END", m.key, f"fim da partida marcada sem gravação ({(m.end_ns - m.ns) / 1e9:.1f} s)")
                    return ENDED, f"marcada às {iso(m.wall_ms)[11:19]}", m.key
            m = _PreMark(f"marca-{iso(wall)}", self.clock(), wall)
            self.pre_marks.append(m)
            self._journal("MARK_START", m.key, "partida marcada sem gravação em andamento; abre a próxima sessão")
            return ARMED, None, m.key

    def _journal(self, event, key, details):
        """Diario global das marcacoes feitas fora de gravacao (marcas.csv na pasta das sessoes)."""
        try:
            os.makedirs(self.store.root, exist_ok=True)
            path = os.path.join(self.store.root, "marcas.csv")
            new = not os.path.exists(path)
            with open(path, "a", encoding="utf-8", newline="") as f:
                if new:
                    f.write(csv_line(["hora", "evento", "marca", "detalhes"]) + "\n")
                f.write(csv_line([iso(int(time.time() * 1000)), event, key, details]) + "\n")
            return True
        except OSError:
            return False

    def _meta_key(self, s, m):
        """Prefixo em sessao.properties da marcacao feita antes da gravacao (marca_antes_1, _2...)."""
        same = [x for x in self.pre_marks if x.session is s and x.attempt is None]
        return f"marca_antes_{same.index(m) + 1}"

    def set_outcome(self, key, outcome):
        """Resultado pela chave de mark() (mesmo depois do fim da gravacao, e nunca em outra sessao com o mesmo
        "T1"). Devolve True se o resultado foi gravado."""
        with self._lock:
            for m in self.pre_marks:
                if m.key == key:
                    journaled = self._journal("MARK_RESULT", key, outcome)
                    if m.session is None:
                        # a gravacao ainda nao abriu: o resultado vai com a marcacao para a sessao quando ela abrir
                        m.outcome = outcome
                        return journaled
                    if m.attempt:
                        return m.session.set_outcome(m.attempt, outcome)
                    m.outcome = outcome
                    return m.session.note("MARK_RESULT", f"resultado da partida marcada antes da gravação ({m.key}): {outcome}",
                                          {f"{self._meta_key(m.session, m)}_resultado": outcome})
            sid, _, attempt = key.rpartition("/")
            s = self.recent.get(sid)
            return bool(s and s.set_outcome(attempt, outcome))

    def _pending_marks(self, cfg):
        """Ha marcacao recente esperando gravacao? As vencidas saem (registradas no diario)."""
        with self._lock:
            now = self.clock()
            keep = []
            for m in self.pre_marks:
                if m.session is None and (now - m.ns) // 1_000_000 > cfg.mark_valid_ms:
                    self._journal("MARK_EXPIRED", m.key, f"nenhuma gravação começou em {cfg.mark_valid_ms // 60_000} min "
                                                         "(adaptador fora de alcance?)")
                else:
                    keep.append(m)
            while len(keep) > 20 and keep[0].session is not None:
                keep.pop(0)
            self.pre_marks = keep
            return any(m.session is None for m in keep)

    def _attach_marks(self, s, now):
        """Leva as marcacoes feitas antes da gravacao para a sessao: a aberta vira a tentativa (horario real no
        evento); a ja encerrada fica registrada com o horario real, sem inventar amostras da janela."""
        with self._lock:
            for m in [m for m in self.pre_marks if m.session is None]:
                m.session = s
                ago = (now - m.ns) / 1e9
                if m.end_ns is None:
                    aid = s.toggle_attempt()
                    if not aid:
                        continue
                    m.attempt = aid
                    s.put_meta({f"inicio_real_{aid}": iso(m.wall_ms)})
                    s.event("ATTEMPT_MARKED_EARLY", f"tentativa marcada às {iso(m.wall_ms)}, {ago:.1f} s antes do início da "
                                                    f"gravação ({m.key}); o começo do giro pode não ter amostras")
                else:
                    s.event("ATTEMPT_BEFORE_RECORDING",
                            f"partida marcada de {iso(m.wall_ms)} a {iso(m.end_wall_ms or m.wall_ms)} "
                            f"({(m.end_ns - m.ns) / 1e9:.1f} s, {m.key}), antes de a gravação abrir: sem leituras da ECU "
                            "nessa janela; não é RPM zero")
                    s.protect(f"partida marcada antes da gravação ({m.key})")
                    k = self._meta_key(s, m)
                    meta = {f"{k}_inicio": iso(m.wall_ms), f"{k}_fim": iso(m.end_wall_ms or m.wall_ms), f"{k}_marca": m.key}
                    if m.outcome:
                        meta[f"{k}_resultado"] = m.outcome
                        s.event("MARK_RESULT", f"resultado informado antes de a gravação abrir ({m.key}): {m.outcome}")
                    s.put_meta(meta)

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
            # mesma escolha de adaptador: aproveita a medicao de leitura rapida da ultima conexao
            if self.last_elm is not None and not elm.speed.measured:
                elm.speed = self.last_elm.speed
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
                # volta a vigiar com o adaptador em uso (o da reconexao, se a captura reconectou)
                if self.last_elm is not None:
                    elm = self.last_elm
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
            if self._pending_marks(cfg):
                return "partida marcada pelo usuário"
            q = elm.request("0100", 1000)
            if q.status == QueryStatus.TRANSPORT_ERROR:
                return None
            # init com a ignicao desligada: protocolo desconhecido ("A0") e a resposta da central, quando ela acorda,
            # chega num formato que o programa nao interpreta. Rele o ATDPN e repete o 0100.
            if not elm.protocol_detected and q.status not in (QueryStatus.NO_DATA, QueryStatus.TIMEOUT):
                change = elm.refresh_protocol()
                if change:
                    self.identity.append(f"protocolo {change} (ATDPN) quando a central acordou")
                    q = elm.request("0100", 1000)
                    if q.status == QueryStatus.TRANSPORT_ERROR:
                        return None
            if q.ok:
                change = elm.update_signature(q)
                if change:
                    self.identity.append(f"identificação da ECU {change}")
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
            # espera em fatias curtas: uma marcacao feita agora abre a gravacao sem esperar o proximo ciclo
            left = cfg.ecu_poll_ms
            while left > 0 and self.is_enabled() and not self._pending_marks(cfg):
                st = min(left, 100)
                self.sleep(st)
                left -= st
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
        # perfil da preparacao com a central ainda nao identificada nesta conexao: vale so como provisorio
        confirmed = bool(caps.ecu) and caps.ecu == elm.ecu_signature
        if not caps.saved_at:
            meta["identificacao_ecu"] = "sem preparação"
        elif confirmed:
            meta["identificacao_ecu"] = "confirmada"
        elif not elm.ecu_signature:
            meta["identificacao_ecu"] = "provisória: a central ainda não respondeu ao 0100 nesta conexão"
        else:
            meta["identificacao_ecu"] = "provisória: preparação sem identificação da central (refaça a varredura)"
        if not elm.protocol_detected:
            meta["protocolo_status"] = "não detectado (adaptador iniciado com a central desligada)"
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
        if not confirmed and caps.saved_at:
            s.event("ECU_UNCONFIRMED", f"perfil {meta['identificacao_ecu']}")
        for i in self.identity:
            s.event("ECU_IDENTIFIED", i)
        self.identity = []
        self._write_pre_roll(s)
        # marcas e publicacao da sessao sob o mesmo bloqueio de mark(): um toque nesse instante ja vai para a sessao
        with self._lock:
            self._attach_marks(s, now)
            self.recent[s.id] = s
            while len(self.recent) > 20:
                self.recent.pop(next(iter(self.recent)))
            self.current = s
        cap = None
        try:
            cap = CrankCapture(elm, s, caps, self.timing(cfg), reconnect=self.connect, sleep=self.sleep,
                               full=full is not None, dtc_snapshots=True, better_profile=self._better_profile(caps),
                               good_start=self.good_start, on_spin=lambda sp, _: self.status(spin.headline(sp)))
            report = cap.run(self.is_enabled, self.on_cycle)
        finally:
            self.current = None
            self.last = s
            self.last_elm = cap.elm if cap is not None else elm
            self.last_end = self.clock()
            self.last_id = s.id
        self.on_report(s, report)
        try:
            self.prune()
        except Exception:
            pass
        return report

    def _better_profile(self, caps):
        def better(e):
            c = self.cache.get(e.protocol, SLOT_FULL, e.ecu_signature) or self.cache.get(e.protocol, SLOT_CRANK, e.ecu_signature)
            return c is not None and bool(c.ecu) and c.ecu == e.ecu_signature and c.ecu != caps.ecu
        return better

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
