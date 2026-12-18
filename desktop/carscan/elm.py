"""Comunicacao com o ELM327: um comando em voo, status estruturado e validacao dos quadros."""
import time
from dataclasses import dataclass, field
from enum import Enum


class QueryStatus(str, Enum):
    OK = "OK"
    NO_DATA = "NO_DATA"                      # ninguem respondeu no barramento
    TIMEOUT = "TIMEOUT"                      # o adaptador nao devolveu o prompt no prazo
    NEGATIVE_RESPONSE = "NEGATIVE_RESPONSE"  # 7F + NRC
    BUS_ERROR = "BUS_ERROR"                  # CAN ERROR, BUS ERROR, UNABLE TO CONNECT...
    ADAPTER_ERROR = "ADAPTER_ERROR"          # "?", ERROR, STOPPED, BUFFER FULL
    TRANSPORT_ERROR = "TRANSPORT_ERROR"      # porta/Bluetooth caiu
    PARSE_ERROR = "PARSE_ERROR"              # resposta curta, truncada, ISO-TP invalido
    UNEXPECTED_RESPONSE = "UNEXPECTED_RESPONSE"  # resposta de outro servico/PID/DID
    NOT_SAMPLED = "NOT_SAMPLED"              # nao lido neste ciclo

    def __str__(self):
        return self.value


@dataclass
class Exchange:
    command: str
    lines: list
    prompt_received: bool
    started_ns: int
    finished_ns: int
    orphan: str = ""

    @property
    def latency_ms(self):
        return (self.finished_ns - self.started_ns) // 1_000_000

    @property
    def raw(self):
        return " | ".join(self.lines)


@dataclass
class QueryResult:
    command: str
    status: QueryStatus
    responses: dict = field(default_factory=dict)
    exchange: Exchange = None
    error: str = None

    @property
    def raw(self):
        return self.exchange.raw if self.exchange else ""

    @property
    def latency_ms(self):
        return self.exchange.latency_ms if self.exchange else None

    @property
    def ok(self):
        return self.status == QueryStatus.OK

    def with_status(self, status, error=None):
        return QueryResult(self.command, status, self.responses, self.exchange, error if error is not None else self.error)


class TransportError(IOError):
    pass


ERRORS = ("NO DATA", "UNABLE TO CONNECT", "CAN ERROR", "BUS ERROR", "BUS BUSY", "STOPPED",
          "ERROR", "?", "FB ERROR", "DATA ERROR", "BUFFER FULL", "<RX ERROR")
BUS_ERRORS = ("UNABLE TO CONNECT", "CAN ERROR", "BUS ERROR", "BUS BUSY", "FB ERROR", "DATA ERROR", "<RX ERROR")
ADAPTER_ERRORS = ("STOPPED", "BUFFER FULL", "ERROR", "?")


def text_status(lines):
    up = [l.upper() for l in lines]
    if any(l.startswith("NO DATA") for l in up):
        return QueryStatus.NO_DATA
    if any(l.startswith(e) for l in up for e in BUS_ERRORS):
        return QueryStatus.BUS_ERROR
    if any(l.startswith(e) for l in up for e in ADAPTER_ERRORS):
        return QueryStatus.ADAPTER_ERROR
    return None


def classify(cmd, ex, parsed, expected_rx=None):
    """Classifica a resposta a um pedido de diagnostico (ex.: '010C', '222016')."""
    if not ex.prompt_received:
        return QueryStatus.TIMEOUT, f"sem prompt em {ex.latency_ms} ms"
    try:
        service = int(cmd[:2], 16)
    except ValueError:
        service = None
    relevant = {k: v for k, v in parsed.items() if expected_rx is None or k == expected_rx}
    if service is not None:
        if any(v and v[0] == service + 0x40 for v in relevant.values()):
            return QueryStatus.OK, None
        for v in relevant.values():
            if len(v) >= 3 and v[0] == 0x7F and v[1] == service:
                return QueryStatus.NEGATIVE_RESPONSE, f"NRC 0x{v[2]:02X}"
    ts = text_status(ex.lines)
    if ts:
        return ts, ex.raw
    if not ex.lines:
        return QueryStatus.NO_DATA, "resposta vazia"
    if expected_rx is not None and not relevant and parsed:
        return QueryStatus.NO_DATA, f"{expected_rx} não respondeu; responderam {', '.join(parsed)}"
    if any(v for v in relevant.values()):
        return QueryStatus.UNEXPECTED_RESPONSE, ex.raw
    return QueryStatus.PARSE_ERROR, ex.raw


class SerialTransport:
    """Porta serial/Bluetooth/Wi-Fi via pyserial (COM5, /dev/rfcomm0, socket://ip:porta)."""

    def __init__(self, port, baud=38400):
        try:
            import serial
        except ImportError:
            raise SystemExit("Falta o pyserial. Instale com:  pip install pyserial")
        self.ser = serial.serial_for_url(port, baudrate=baud, timeout=0)

    def write(self, data):
        try:
            self.ser.write(data)
            self.ser.flush()
        except Exception as e:
            raise TransportError(str(e))

    def read_available(self):
        try:
            n = self.ser.in_waiting
            return self.ser.read(n) if n else b""
        except Exception as e:
            raise TransportError(str(e))

    def close(self):
        try:
            self.ser.close()
        except Exception:
            pass


class Elm327:
    """Mesma logica do Elm327.kt: um comando em voo, ressincronizacao apos timeout, quadros validados."""

    def __init__(self, transport, resync_ms=400, clock=time.monotonic_ns, verbose=False):
        self.t = transport
        self.resync_ms = resync_ms
        self.clock = clock
        self.verbose = verbose
        self.protocol = ""
        self.is_can = False
        self.init_issues = []
        self.ecu_responded = False
        self._needs_resync = False
        self._failed_resyncs = 0

    @property
    def is_can11(self):
        return self.protocol in ("6", "8")

    def close(self):
        self.t.close()

    # -- transporte ---------------------------------------------------------
    def _drain(self):
        return self.t.read_available().decode("ascii", "ignore")

    def _read_until_prompt(self, timeout_ms):
        buf = ""
        end = self.clock() + timeout_ms * 1_000_000
        while self.clock() < end:
            chunk = self.t.read_available()
            if chunk:
                buf += chunk.decode("ascii", "ignore")
                if ">" in buf:
                    return buf, True
            else:
                time.sleep(0.002)
        return buf, False

    def _resync(self):
        """Depois de um comando sem prompt: espera o prompt pendente ou envia ATI (so leitura)."""
        if not self._needs_resync:
            return ""
        orphan, ok = self._read_until_prompt(self.resync_ms)
        if not ok:
            self.t.write(b"ATI\r")
            more, ok = self._read_until_prompt(self.resync_ms * 2)
            orphan += more
        if ok:
            self._needs_resync = False
            self._failed_resyncs = 0
            time.sleep(0.005)
            orphan += self._drain()
        else:
            self._failed_resyncs += 1
            if self._failed_resyncs >= 3:
                raise TransportError(f"adaptador não responde (sem prompt após {self._failed_resyncs} ressincronizações)")
        return orphan

    def exchange(self, cmd, timeout_ms=5000):
        orphan = self._drain()
        orphan += self._resync()
        if self._needs_resync:
            t = self.clock()
            return Exchange(cmd, [], False, t, t, " ".join(orphan.replace(">", " ").split()))
        orphan += self._drain()
        start = self.clock()
        self.t.write((cmd + "\r").encode("ascii"))
        text, prompt = self._read_until_prompt(timeout_ms)
        finished = self.clock()
        if not prompt:
            self._needs_resync = True
        lines = [l.strip() for l in text.replace(">", "").replace("\r", "\n").split("\n")]
        lines = [l for l in lines if l and l != cmd and not l.startswith("SEARCHING") and not l.startswith("BUS INIT")]
        orph = " ".join(orphan.replace(">", " ").split())
        if self.verbose:
            print(f"  >> {cmd}  << {lines}{'' if prompt else ' [sem prompt]'}{f' [descartado: {orph}]' if orph else ''}")
        return Exchange(cmd, lines, prompt, start, finished, orph)

    def send(self, cmd, timeout_ms=5000):
        return self.exchange(cmd, timeout_ms).lines

    def request(self, cmd, timeout_ms=5000, expected_rx=None):
        """Pedido de diagnostico com resultado estruturado. Nunca lanca excecao de transporte."""
        try:
            ex = self.exchange(cmd, timeout_ms)
        except (TransportError, OSError) as e:
            return QueryResult(cmd, QueryStatus.TRANSPORT_ERROR, error=str(e) or type(e).__name__)
        responses, issues = self.parse_detailed(ex.lines)
        status, err = classify(cmd, ex, responses, expected_rx)
        if status not in (QueryStatus.OK, QueryStatus.NEGATIVE_RESPONSE, QueryStatus.TIMEOUT):
            for ecu, msg in issues.items():
                if expected_rx is None or ecu == expected_rx:
                    status, err = QueryStatus.PARSE_ERROR, f"{ecu}: {msg}"
                    break
        if ex.orphan:
            err = "; ".join(x for x in (err, f"descartado antes do envio: {ex.orphan}") if x)
        return QueryResult(cmd, status, responses, ex, err)

    def init(self):
        issues = []
        z = self.send("ATZ", 3000)
        if not any("ELM" in l.upper() for l in z):
            issues.append(f"ATZ: {' '.join(z)}")
        time.sleep(0.5)
        for c in ("ATE0", "ATL0", "ATS1", "ATH1", "ATAT1", "ATSP0"):
            r = self.send(c)
            if not any(l.upper().endswith("OK") for l in r):
                issues.append(f"{c}: {' '.join(r) or 'sem resposta'}")
        version = " ".join(self.send("ATI"))
        first = self.send("0100", 10000)
        dpn = "".join(self.send("ATDPN")).upper().strip()
        self.protocol = dpn[1:] if len(dpn) == 2 and dpn[0] == "A" else dpn
        self.is_can = self.protocol in ("6", "7", "8", "9", "A", "B", "C")
        self.ecu_responded = any(v and v[0] == 0x41 for v in self.parse(first).values())
        self.init_issues = issues
        return version, first

    def protocol_name(self):
        return " ".join(self.send("ATDP"))

    def adapter_voltage(self, timeout_ms=1000):
        """Tensao medida pelo ELM327 (ATRV). O valor so vem com status OK."""
        try:
            ex = self.exchange("ATRV", timeout_ms)
        except (TransportError, OSError) as e:
            return QueryResult("ATRV", QueryStatus.TRANSPORT_ERROR, error=str(e)), None
        v = None
        if ex.lines:
            try:
                v = float(ex.lines[0].upper().replace("V", "").strip())
            except ValueError:
                v = None
        if not ex.prompt_received:
            status = QueryStatus.TIMEOUT
        elif v is not None:
            status = QueryStatus.OK
        else:
            status = text_status(ex.lines) or QueryStatus.PARSE_ERROR
        err = f"valor {v} V descartado (resposta incompleta)" if status != QueryStatus.OK and v is not None else None
        return QueryResult("ATRV", status, exchange=ex, error=err), (v if status == QueryStatus.OK else None)

    def battery_voltage(self):
        return self.adapter_voltage()[1]

    # -- parser ---------------------------------------------------------------
    def parse(self, lines):
        return self.parse_detailed(lines)[0]

    def parse_detailed(self, lines):
        """Bytes por modulo + problemas de integridade (quadro truncado, ISO-TP fora de ordem)."""
        out, issues, frames = {}, {}, {}
        for line in lines:
            up = line.upper()
            if any(up.startswith(e) for e in ERRORS):
                continue
            toks = up.split()
            if not toks:
                continue
            try:
                if self.is_can:
                    if len(toks[0]) == 3:
                        frames.setdefault(toks[0], []).append([int(t, 16) for t in toks[1:]])
                    elif len(toks) > 4:
                        frames.setdefault("".join(toks[:4]), []).append([int(t, 16) for t in toks[4:]])
                else:
                    b = [int(t, 16) for t in toks]
                    if len(b) < 5:
                        continue
                    out.setdefault(f"{b[2]:02X}", []).extend(b[3:-1])
            except ValueError:
                continue
        for ecu, fl in frames.items():
            payload, length, next_seq, issue = [], None, 1, None
            for f in fl:
                if not f:
                    continue
                kind = f[0] >> 4
                if kind == 0:
                    n = f[0] & 0x0F
                    if n == 0 or len(f) - 1 < n:
                        issue = f"quadro truncado: declarou {n} bytes, chegaram {len(f) - 1}"
                    length, payload = n, f[1:1 + n]
                elif kind == 1:
                    if len(f) < 2:
                        issue = "primeiro quadro incompleto"
                        continue
                    length, payload, next_seq = ((f[0] & 0x0F) << 8) | f[1], f[2:], 1
                elif kind == 2:
                    seq = f[0] & 0x0F
                    if length is None:
                        issue = "quadro consecutivo sem primeiro quadro"
                    elif seq != next_seq:
                        issue = f"sequência ISO-TP fora de ordem (esperado {next_seq}, veio {seq})"
                    next_seq = (seq + 1) & 0x0F
                    payload = payload + f[1:]
                else:
                    issue = f"PCI desconhecido {f[0]:02X}"
            if issue is None and length is not None and len(payload) < length:
                issue = f"resposta truncada: {len(payload)} de {length} bytes"
            if issue:
                issues[ecu] = issue
            else:
                out[ecu] = payload[:length] if length is not None else payload
        return out, issues

    def query(self, cmd, timeout_ms=5000):
        return self.parse(self.send(cmd, timeout_ms))
