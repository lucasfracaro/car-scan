"""ELM327 simulado e utilitarios de teste (equivalentes ao FakeElm.kt / TestSupport.kt)."""
import csv as _csv
import io
import os
import shutil
import tempfile
import threading
import time
import unittest

from carscan.crank import CrankTiming
from carscan.discovery import Capabilities
from carscan.elm import Elm327, TransportError
from carscan.session import read_props

INIT = {"ATZ": "ELM327 v1.5", "ATI": "ELM327 v1.5", "ATDPN": "A6", "ATDP": "AUTO, ISO 15765-4 (CAN 11/500)",
        "0100": "7E8 06 41 00 BE 3E B8 11", "ATRV": "12.4V"}


def init(cmd):
    """Respostas de inicializacao de um adaptador em CAN 11 bits 500 kbps (protocolo 6)."""
    if cmd in INIT:
        return INIT[cmd]
    return "OK" if cmd.startswith("AT") else None


def can(rx, *b):
    return f"{rx} {len(b):02X} " + " ".join(f"{x:02X}" for x in b)


def rpm(v):
    raw = int(v * 4)
    return can("7E8", 0x41, 0x0C, raw >> 8, raw & 0xFF)


def did(d, *payload):
    return can("7E8", 0x62, int(d[:2], 16), int(d[2:], 16), *payload)


class FakeElm:
    """responder(cmd) -> texto (sem prompt), None (silencio), 'RAW:texto' (sem prompt) ou 'DELAY:ms:texto'."""

    def __init__(self, responder):
        self.responder = responder
        self.disconnected = False
        self.mute = False
        self.commands = []
        self._buf = bytearray()
        self._line = ""
        self._lock = threading.Lock()

    def inject(self, text):
        """Coloca bytes na entrada como se o adaptador tivesse mandado agora."""
        self._push(text)

    def _push(self, text):
        with self._lock:
            self._buf += text.encode("ascii")

    def write(self, data):
        if self.disconnected:
            raise TransportError("socket closed")
        for ch in data.decode("ascii"):
            if ch != "\r":
                self._line += ch
                continue
            cmd, self._line = self._line, ""
            self.commands.append(cmd)
            if self.mute:
                continue
            resp = self.responder(cmd)
            if resp is None:
                continue
            if resp.startswith("RAW:"):
                self._push(resp[4:])
            elif resp.startswith("DELAY:"):
                _, ms, text = resp.split(":", 2)
                threading.Timer(int(ms) / 1000, lambda t=text: self._push(t + "\r\r>")).start()
            else:
                self._push(resp + "\r\r>")

    def read_available(self):
        if self.disconnected:
            raise TransportError("socket closed")
        with self._lock:
            out = bytes(self._buf)
            self._buf.clear()
        return out

    def close(self):
        pass

    def elm(self):
        return Elm327(self, resync_ms=30)


def connected_elm(ecu):
    """Adaptador simulado ja inicializado em CAN; ecu(cmd) responde aos pedidos de diagnostico."""
    state = {"init": True}
    fake = FakeElm(lambda c: init(c) if c.startswith("AT") or (state["init"] and c == "0100") else ecu(c))
    e = fake.elm()
    e.init()
    state["init"] = False
    return fake, e


def parse_csv(path):
    with open(path, encoding="utf-8", newline="") as f:
        return list(_csv.reader(f))


def wide_rows(d):
    rows = parse_csv(os.path.join(d, "dados.csv"))
    head = rows[0]
    for r in rows[1:]:
        assert len(r) == len(head), f"linha com {len(r)} colunas, cabeçalho tem {len(head)}: {r}"
    return [dict(zip(head, r)) for r in rows[1:]]


def long_rows(d):
    rows = parse_csv(os.path.join(d, "amostras.csv"))
    return [dict(zip(rows[0], r)) for r in rows[1:]]


def events(s):
    return parse_csv(os.path.join(s.dir, "eventos.csv"))[1:]


def props(d):
    return read_props(os.path.join(d, "sessao.properties"))


def sampled(rows, cid):
    return [r for r in rows if r[f"{cid}_status"] != "NOT_SAMPLED"]


class StopAfter:
    def __init__(self, n):
        self.n, self.calls = n, 0

    def __call__(self):
        self.calls += 1
        return self.calls - 1 < self.n


def until_rows(s, n):
    return lambda: s.rows < n


class StepClock:
    """Cada leitura do relogio monotonico avanca step_ms."""

    def __init__(self, step_ms):
        self.step, self.t = step_ms, 0

    def wall_ms(self):
        return 1_766_000_000_000 + self.t // 1_000_000

    def mono_ns(self):
        self.t += self.step * 1_000_000
        return self.t


def caps(dids, pids=(0x0C, 0x05, 0x0F)):
    return Capabilities("6", set(pids), list(dids), {}, None, "teste")


FAST = CrankTiming(pid_timeout_ms=50, did_timeout_ms=50, silent_poll_ms=1, reconnect_delays_ms=(1, 1, 1))


class TmpCase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="carscan_")

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def new_folder(self):
        return tempfile.mkdtemp(dir=self.tmp)
