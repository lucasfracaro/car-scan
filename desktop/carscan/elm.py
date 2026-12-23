"""Comunicacao com o ELM327: um comando em voo, status estruturado e validacao dos quadros."""
import re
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
ID_REGEX = re.compile(r"ELM|STN|OBD|V\d")
QUIET_MS = 10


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


@dataclass
class ReadSpeed:
    """Atalhos que se mostraram validos e mais rapidos nesta conexao (ver fast_read.measure). Tudo desligado = um
    sinal por pedido, esperando o prazo do adaptador, que funciona em qualquer ELM327."""
    count_hint: bool = False   # numero de respostas esperadas no fim do pedido ("010C1")
    multi_did: bool = False    # ate 3 DIDs no mesmo pedido do servico 22
    multi_hint: bool = False   # numero de quadros esperados tambem no pedido de varios DIDs
    measured: bool = False
    note: str = ""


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
        self.speed = ReadSpeed()
        self._ecu_header = False     # cabecalho apontado so para a injecao: so entao "1 resposta" e a resposta certa
        self._plain_only = set()     # pedidos em que o numero de respostas nao funcionou nesta conexao
        self._needs_resync = False
        self._failed_resyncs = 0
        self.id_text = None          # texto do ATI: marca inequivoca de fronteira na ressincronizacao
        self.ecu_signature = ""      # resposta ao 0100: nao misturar capacidades de outra central
        self._carry = ""             # bytes depois de um prompt, no mesmo pacote

    @property
    def is_can11(self):
        return self.protocol in ("6", "8")

    def close(self):
        self.t.close()

    # -- transporte ---------------------------------------------------------
    def _drain(self):
        out, self._carry = self._carry, ""
        return out + self.t.read_available().decode("ascii", "ignore")

    def _read_until_prompt(self, timeout_ms):
        """Le ate o primeiro '>' ou o prazo. O que vier depois do prompt no mesmo pacote fica guardado como orfao."""
        buf = ""

        def feed(text):
            nonlocal buf
            i = text.find(">")
            if i < 0:
                buf += text
                return False
            buf += text[:i + 1]
            self._carry += text[i + 1:]
            return True
        if self._carry:
            c, self._carry = self._carry, ""
            if feed(c):
                return buf, True
        end = self.clock() + timeout_ms * 1_000_000
        while self.clock() < end:
            chunk = self.t.read_available()
            if chunk:
                if feed(chunk.decode("ascii", "ignore")):
                    return buf, True
            else:
                time.sleep(0.002)
        return buf, False

    def _is_id_text(self, text):
        if self.id_text:
            return self.id_text in text
        return bool(ID_REGEX.search(text.upper()))

    def _resync(self, orphan):
        """Depois de um comando sem prompt: espera o prompt pendente; envia ATI e so considera o canal limpo
        quando chega a identificacao do adaptador seguida de prompt (prompt sem ela e do comando anterior);
        depois exige um instante de silencio. Tres falhas seguidas = TransportError (reconectar)."""
        if not self._needs_resync:
            return ""
        got = ""
        if ">" not in orphan:
            more, _ = self._read_until_prompt(self.resync_ms)
            got += more
        ok, tries = False, 0
        while not ok and tries < 2:
            tries += 1
            self.t.write(b"ATI\r")
            end = self.clock() + self.resync_ms * 2 * 1_000_000
            while not ok:
                left = (end - self.clock()) // 1_000_000
                if left <= 0:
                    break
                chunk, prompt = self._read_until_prompt(left)
                got += chunk
                if not prompt:
                    break
                if self._is_id_text(chunk):
                    ok = True
        if ok:
            time.sleep(QUIET_MS / 1000)
            tail = self._drain()
            got += tail
            if ">" in tail:
                ok = False  # chegou mais um prompt: fronteira incerta
        if ok:
            self._needs_resync = False
            self._failed_resyncs = 0
        else:
            self._failed_resyncs += 1
            if self._failed_resyncs >= 3:
                raise TransportError(f"adaptador não responde (sem fronteira segura após {self._failed_resyncs} ressincronizações)")
        return got

    def exchange(self, cmd, timeout_ms=5000):
        orphan = self._drain()
        if ">" in orphan:
            self._needs_resync = True  # prompt solto sem comando pendente: so segue depois de ressincronizar
        orphan += self._resync(orphan)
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
        if cmd == "ATZ":
            self._ecu_header = False
        if cmd.startswith("ATSH"):
            self._ecu_header = cmd == "ATSH7E0" and any(l.upper() == "OK" for l in lines)
        return Exchange(cmd, lines, prompt, start, finished, orph)

    def send(self, cmd, timeout_ms=5000):
        return self.exchange(cmd, timeout_ms).lines

    def request(self, cmd, timeout_ms=5000, expected_rx=None, frames=None, retry_plain=True):
        """Pedido de diagnostico com resultado estruturado. Nunca lanca excecao de transporte.
        frames = quadros esperados: vai como ultimo digito do pedido e o adaptador devolve assim que eles chegam, sem
        esperar o prazo por mais respostas. So vale com o cabecalho apontado para a injecao. Resposta cortada, recusada
        pelo adaptador ou "pendente" repete o pedido comum (retry_plain)."""
        if frames is None or not 1 <= frames <= 15 or not self._ecu_header or cmd in self._plain_only:
            return self._request_once(cmd, cmd, timeout_ms, expected_rx)
        fast = self._request_once(cmd, f"{cmd}{frames:X}", timeout_ms, expected_rx)
        suspect = fast.status in (QueryStatus.PARSE_ERROR, QueryStatus.UNEXPECTED_RESPONSE, QueryStatus.ADAPTER_ERROR) or (
            fast.status == QueryStatus.NEGATIVE_RESPONSE and any(len(v) >= 3 and v[2] == 0x78 for v in fast.responses.values()))
        if not suspect or not retry_plain:
            return fast
        plain = self._request_once(cmd, cmd, timeout_ms, expected_rx)
        if plain.ok:
            self._plain_only.add(cmd)
        return plain

    def _request_once(self, cmd, wire, timeout_ms, expected_rx):
        """cmd = pedido logico (registrado na gravacao); wire = texto enviado ao adaptador."""
        try:
            ex = self.exchange(wire, timeout_ms)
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
        v = version.strip()
        self.id_text = v if len(v) >= 4 and ID_REGEX.search(v.upper()) else None
        first = self.send("0100", 10000)
        self._read_protocol()
        ok = [(k, d) for k, d in sorted(self.parse(first).items(), key=lambda kv: (kv[0] != "7E8", kv[0]))
              if len(d) >= 6 and d[0] == 0x41 and d[1] == 0x00]
        self.ecu_responded = bool(ok)
        self.ecu_signature = f"{ok[0][0]}:" + "".join(f"{b:02X}" for b in ok[0][1][:6]) if ok else ""
        self.init_issues = issues
        return version, first

    @property
    def protocol_detected(self):
        """True quando o ATDPN informou um protocolo de fato (com a ECU desligada no init o adaptador fica em "A0")."""
        p = self.protocol
        return len(p) == 1 and p != "0" and p in "123456789ABC"

    def _read_protocol(self):
        dpn = "".join(self.send("ATDPN")).upper().strip()
        self.protocol = dpn[1:] if len(dpn) == 2 and dpn[0] == "A" else dpn
        self.is_can = self.protocol in ("6", "7", "8", "9", "A", "B", "C")

    def refresh_protocol(self):
        """Rele o protocolo com ATDPN (so leitura) quando a central acorda depois do init. Devolve a mudanca
        ("0 -> 6") ou None."""
        before = self.protocol
        self._read_protocol()
        return f"{before} -> {self.protocol}" if self.protocol != before else None

    def update_signature(self, q):
        """Atualiza a identificacao da ECU com uma resposta valida ao 0100. Devolve a mudanca ou None."""
        ok = [(k, d) for k, d in sorted(q.responses.items(), key=lambda kv: (kv[0] != "7E8", kv[0]))
              if len(d) >= 6 and d[0] == 0x41 and d[1] == 0x00]
        if not ok:
            return None
        sig = f"{ok[0][0]}:" + "".join(f"{b:02X}" for b in ok[0][1][:6])
        self.ecu_responded = True
        if sig == self.ecu_signature:
            return None
        before = self.ecu_signature or "desconhecida"
        self.ecu_signature = sig
        return f"{before} -> {sig}"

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
        """Bytes por modulo + problemas de integridade: quadro truncado, ISO-TP fora de ordem, quadro consecutivo
        sem mensagem em andamento, quadro unico no meio de mensagem, mais de uma resposta do mesmo modulo, byte
        invalido e checksum errado (protocolos nao CAN). Modulo com problema fica fora das respostas."""
        out, issues, frames = {}, {}, {}

        def hx(t):
            return int(t, 16) if len(t) == 2 and all(c in "0123456789ABCDEF" for c in t) else None
        for line in lines:
            up = line.upper()
            if any(up.startswith(e) for e in ERRORS):
                continue
            toks = up.split()
            if not toks:
                continue
            if self.is_can:
                if len(toks[0]) == 3 and all(c in "0123456789ABCDEF" for c in toks[0]):
                    ecu, data = toks[0], toks[1:]
                elif len(toks) > 4 and all(hx(t) is not None for t in toks[:4]):
                    ecu, data = "".join(toks[:4]), toks[4:]
                else:
                    continue
                b = [hx(t) for t in data]
                if any(x is None for x in b):
                    issues.setdefault(ecu, f"byte inválido na resposta: {line}")
                    continue
                frames.setdefault(ecu, []).append(b)
            else:
                b = [hx(t) for t in toks]
                if any(x is None for x in b) or len(b) < 5:
                    continue
                ecu = f"{b[2]:02X}"
                if sum(b[:-1]) & 0xFF != b[-1]:
                    issues.setdefault(ecu, f"checksum errado: {line}")
                    continue
                out.setdefault(ecu, []).extend(b[3:-1])
        for ecu, fl in frames.items():
            if ecu in issues:
                continue
            messages, payload, length, in_progress, next_seq, issue = [], [], 0, False, 1, None
            for f in fl:
                if issue:
                    break
                if not f:
                    continue
                kind = f[0] >> 4
                if kind == 0:
                    n = f[0] & 0x0F
                    if in_progress:
                        issue = "quadro único no meio de uma mensagem de vários quadros"
                    elif n == 0 or n > 7 or len(f) - 1 < n:
                        issue = f"quadro truncado: declarou {n} bytes, chegaram {len(f) - 1}"
                    else:
                        messages.append(f[1:1 + n])
                elif kind == 1:
                    if in_progress:
                        issue = "novo primeiro quadro antes de terminar a mensagem anterior"
                    elif len(f) < 2:
                        issue = "primeiro quadro incompleto"
                    else:
                        length = ((f[0] & 0x0F) << 8) | f[1]
                        if length < 8:
                            issue = f"primeiro quadro com tamanho inválido ({length})"
                        payload, next_seq, in_progress = list(f[2:]), 1, True
                elif kind == 2:
                    seq = f[0] & 0x0F
                    if not in_progress:
                        issue = "quadro consecutivo sem mensagem em andamento"
                    elif seq != next_seq:
                        issue = f"sequência ISO-TP fora de ordem (esperado {next_seq}, veio {seq})"
                    else:
                        next_seq = (seq + 1) & 0x0F
                        payload += f[1:]
                        if len(payload) >= length:
                            messages.append(payload[:length])
                            in_progress = False
                else:
                    issue = f"PCI desconhecido {f[0]:02X}"
            if issue is None and in_progress:
                issue = f"resposta truncada: {len(payload)} de {length} bytes"
            finals = [m for m in messages if not (len(m) >= 3 and m[0] == 0x7F and m[2] == 0x78)]
            if issue is None and len(finals) > 1:
                issue = "mais de uma resposta do mesmo módulo"
            if issue:
                issues[ecu] = issue
            elif finals or messages:
                out[ecu] = (finals or messages)[-1]
        return out, issues

    def query(self, cmd, timeout_ms=5000):
        return self.parse(self.send(cmd, timeout_ms))
