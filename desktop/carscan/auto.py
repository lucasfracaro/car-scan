"""Gravacao automatica (mesma logica do AutoRecorder.kt): procura o adaptador, espera a central responder,
grava com o perfil completo (ou o de partida, ou o minimo) ate a central sumir por muito tempo ou a porta
cair, e volta a procurar. Aplica o limite de dias/espaco depois de cada gravacao. Somente leitura no carro."""
import time
from dataclasses import dataclass

from . import obd, retention
from .crank import CrankCapture, CrankTiming, columns
from .discovery import SLOT_CRANK, SLOT_FULL, Capabilities
from .elm import QueryStatus


@dataclass
class AutoSettings:
    retention_days: int = 7
    max_bytes: int = 500 * 1024 * 1024
    idle_retry_ms: int = 60_000
    ecu_poll_ms: int = 5_000
    close_after_silence_ms: int = 30 * 60_000


class AutoRecorder:
    def __init__(self, connect, store, cache, settings, is_enabled, sleep=None, status=lambda s: None,
                 meta=lambda: {}, timing=None, on_report=lambda s, r: None, on_cycle=lambda s: None):
        self.connect = connect
        self.store = store
        self.cache = cache
        self.settings = settings
        self.is_enabled = is_enabled
        self.sleep = sleep or (lambda ms: time.sleep(ms / 1000))
        self.status = status
        self.meta = meta
        self.timing = timing or (lambda cfg: CrankTiming(silent_poll_ms=1000, close_after_silence_ms=cfg.close_after_silence_ms))
        self.on_report = on_report
        self.on_cycle = on_cycle
        self.current = None

    def _pause(self, ms):
        left = ms
        while left > 0 and self.is_enabled():
            s = min(left, 500)
            self.sleep(s)
            left -= s

    def prune(self):
        s = self.settings()
        keep = [self.current.dir] if self.current else []
        return retention.prune(self.store.root, s.retention_days, s.max_bytes, keep=keep)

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
                self.status(f"Adaptador fora de alcance; nova tentativa em {cfg.idle_retry_ms // 1000} s")
                self._pause(cfg.idle_retry_ms)
                continue
            self.status("Adaptador conectado; esperando a central responder (ligue a chave)")
            if self._wait_ecu(elm, cfg):
                self.status("Gravando")
                try:
                    self.record(elm, cfg)
                except Exception as e:
                    self.status(f"Erro na gravação: {e}")
            try:
                elm.close()
            except Exception:
                pass
        self.status("Desligado")

    def _wait_ecu(self, elm, cfg):
        while self.is_enabled():
            q = elm.request("0100", 2000)
            if q.status == QueryStatus.TRANSPORT_ERROR:
                return False
            if q.ok:
                return True
            self._pause(cfg.ecu_poll_ms)
        return False

    def record(self, elm, cfg=None):
        cfg = cfg or self.settings()
        full = self.cache.get(elm.protocol, SLOT_FULL)
        caps = full or self.cache.get(elm.protocol, SLOT_CRANK) or Capabilities.minimal(elm.protocol)
        profile = "completo" if full else ("partida" if caps.saved_at else "mínimo (faça a varredura completa)")
        if elm.is_can11 and caps.dids:
            obd.select_renault(elm)
        meta = dict(self.meta())
        meta.update(perfil=profile, capacidades=caps.saved_at)
        s = self.store.start("auto", columns(caps, full is not None), meta)
        s.event("PROFILE", f"Gravação automática, perfil {profile}; DIDs {' '.join(caps.dids)}")
        self.current = s
        try:
            report = CrankCapture(elm, s, caps, self.timing(cfg), reconnect=self.connect, sleep=self.sleep,
                                  full=full is not None, dtc_snapshots=True).run(self.is_enabled, self.on_cycle)
        finally:
            self.current = None
        self.on_report(s, report)
        try:
            self.prune()
        except Exception:
            pass
        return report
