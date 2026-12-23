"""PIDs OBD2, falhas, VIN e sinais Renault (mesma logica do Obd.kt)."""
import json
import os
from dataclasses import dataclass, field

from .elm import QueryStatus, TransportError

def _u16(d):
    return d[0] * 256 + d[1]


PIDS = {
    # pid: (nome, unidade, nbytes, funcao)
    0x04: ("Carga do motor", "%", 1, lambda d: d[0] * 100 / 255),
    0x05: ("Temp. liquido arrefecimento", "C", 1, lambda d: d[0] - 40),
    0x06: ("Correcao combustivel curta B1", "%", 1, lambda d: d[0] * 100 / 128 - 100),
    0x07: ("Correcao combustivel longa B1", "%", 1, lambda d: d[0] * 100 / 128 - 100),
    0x08: ("Correcao combustivel curta B2", "%", 1, lambda d: d[0] * 100 / 128 - 100),
    0x09: ("Correcao combustivel longa B2", "%", 1, lambda d: d[0] * 100 / 128 - 100),
    0x0A: ("Pressao combustivel", "kPa", 1, lambda d: d[0] * 3),
    0x0B: ("Pressao coletor (MAP)", "kPa", 1, lambda d: d[0]),
    0x0C: ("Rotacao", "rpm", 2, lambda d: _u16(d) / 4),
    0x0D: ("Velocidade", "km/h", 1, lambda d: d[0]),
    0x0E: ("Avanco de ignicao", "graus", 1, lambda d: d[0] / 2 - 64),
    0x0F: ("Temp. ar admissao", "C", 1, lambda d: d[0] - 40),
    0x10: ("Fluxo de ar (MAF)", "g/s", 2, lambda d: _u16(d) / 100),
    0x11: ("Posicao borboleta", "%", 1, lambda d: d[0] * 100 / 255),
    0x1F: ("Tempo desde partida", "s", 2, lambda d: _u16(d)),
    0x21: ("Distancia com luz acesa", "km", 2, lambda d: _u16(d)),
    0x22: ("Pressao flauta (rel.)", "kPa", 2, lambda d: _u16(d) * 0.079),
    0x23: ("Pressao flauta", "kPa", 2, lambda d: _u16(d) * 10),
    0x2C: ("EGR comandado", "%", 1, lambda d: d[0] * 100 / 255),
    0x2D: ("Erro EGR", "%", 1, lambda d: d[0] * 100 / 128 - 100),
    0x2E: ("Purga canister comandada", "%", 1, lambda d: d[0] * 100 / 255),
    0x2F: ("Nivel de combustivel", "%", 1, lambda d: d[0] * 100 / 255),
    0x30: ("Aquecimentos desde apagar codigos", "", 1, lambda d: d[0]),
    0x31: ("Distancia desde apagar codigos", "km", 2, lambda d: _u16(d)),
    0x33: ("Pressao barometrica", "kPa", 1, lambda d: d[0]),
    0x3C: ("Temp. catalisador B1S1", "C", 2, lambda d: _u16(d) / 10 - 40),
    0x3D: ("Temp. catalisador B2S1", "C", 2, lambda d: _u16(d) / 10 - 40),
    0x42: ("Tensao do modulo (ECU)", "V", 2, lambda d: _u16(d) / 1000),
    0x43: ("Carga absoluta", "%", 2, lambda d: _u16(d) * 100 / 255),
    0x44: ("Lambda comandado", "", 2, lambda d: _u16(d) * 2 / 65536),
    0x45: ("Borboleta relativa", "%", 1, lambda d: d[0] * 100 / 255),
    0x46: ("Temp. ambiente", "C", 1, lambda d: d[0] - 40),
    0x47: ("Borboleta B", "%", 1, lambda d: d[0] * 100 / 255),
    0x49: ("Pedal acelerador D", "%", 1, lambda d: d[0] * 100 / 255),
    0x4A: ("Pedal acelerador E", "%", 1, lambda d: d[0] * 100 / 255),
    0x4C: ("Atuador borboleta comandado", "%", 1, lambda d: d[0] * 100 / 255),
    0x52: ("Percentual de etanol", "%", 1, lambda d: d[0] * 100 / 255),
    0x5C: ("Temp. oleo", "C", 1, lambda d: d[0] - 40),
    0x5E: ("Consumo combustivel", "L/h", 2, lambda d: _u16(d) / 20),
}
# sondas lambda convencionais: tensao (0 a 1,275 V) + correcao
for i, pid in enumerate(range(0x14, 0x1C)):
    b, s = i // 4 + 1, i % 4 + 1
    PIDS[pid] = (f"Sonda lambda B{b}S{s} tensao", "V", 2, lambda d: d[0] / 200)
# sondas lambda banda larga (tensao)
for i, pid in enumerate(range(0x24, 0x2C)):
    PIDS[pid] = (f"Sonda banda larga {i + 1} tensao", "V", 4, lambda d: _u16(d[2:4]) * 8 / 65536)

FUEL_SYS = {1: "malha aberta (frio)", 2: "malha fechada (usando sonda)", 4: "malha aberta (carga/corte)",
            8: "malha aberta (falha no sistema)", 16: "malha fechada (falha na sonda)"}


def decode_pid(pid, data):
    if pid in PIDS:
        name, unit, n, fn = PIDS[pid]
        if len(data) >= n:
            return name, round(fn(data[:n]), 3), unit
    if pid == 0x03 and data:
        return "Sistema de combustivel", FUEL_SYS.get(data[0], hex(data[0])), ""
    if pid == 0x01 and len(data) >= 4:
        mil = "ACESA" if data[0] & 0x80 else "apagada"
        return "Luz de injecao / n. de codigos", f"{mil}, {data[0] & 0x7F} codigo(s)", ""
    return None



def fmt(v):
    """Numero com ponto decimal, sem casas inuteis (independe do idioma do sistema)."""
    if isinstance(v, bool):
        return str(v)
    if isinstance(v, (int, float)):
        if v != v or v in (float("inf"), float("-inf")):
            return ""
        if float(v).is_integer() and abs(v) < 1e6:
            return str(int(v))
        return f"{v:.2f}"
    return str(v)


@dataclass
class PidResult:
    query: object
    reading: tuple = None   # (nome, valor, unidade); so existe quando status == OK

    @property
    def status(self):
        return self.query.status


@dataclass
class RSig:
    did: str
    name: str
    bix: int
    len: int
    mul: float
    div: float
    add: float
    sign: bool
    unit: str

    def decode(self, data):
        """data = bytes depois de '62 DID DID'. None se o sinal nao cabe no payload."""
        if (self.bix + self.len + 7) // 8 > len(data):
            return None
        raw = 0
        for i in range(self.len):
            bit = self.bix + i
            raw = (raw << 1) | ((data[bit // 8] >> (7 - bit % 8)) & 1)
        if self.sign and raw & (1 << (self.len - 1)):
            raw -= 1 << self.len
        return raw * self.mul / self.div + self.add

    def __hash__(self):
        return hash((self.did, self.bix, self.len))


def _load_renault():
    path = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "renault_duster_pids.json")
    with open(path, encoding="utf-8") as f:
        d = json.load(f)
    sigs = [RSig(s["did"].upper(), s["name"], s["bix"], s["len"], float(s["mul"]), float(s["div"]),
                 float(s["add"]), bool(s["sign"]), s["unit"]) for s in d["signals"]]
    return d.get("header", "7E0"), d.get("rx", "7E8"), sigs


RENAULT_TX, RENAULT_RX, RENAULT_SIGNALS = _load_renault()
RENAULT_BY_DID = {}
for _s in RENAULT_SIGNALS:
    RENAULT_BY_DID.setdefault(_s.did, []).append(_s)


@dataclass
class DidResult:
    did: str
    query: object
    values: dict = field(default_factory=dict)   # RSig -> valor

    @property
    def status(self):
        return self.query.status

    def status_of(self, sig):
        """Sinal que nao coube no payload vira PARSE_ERROR; os demais ficam OK."""
        if self.status != QueryStatus.OK:
            return self.status
        return QueryStatus.OK if sig in self.values else QueryStatus.PARSE_ERROR


def first_ecu(resp, mode_byte):
    """Dados da primeira resposta valida; prefere o motor (7E8)."""
    for ecu, data in sorted(resp.items(), key=lambda kv: (kv[0] != "7E8", kv[0])):
        if data and data[0] == mode_byte:
            return data
    return None


def _cmd(mode, pid):
    return f"{mode:02X}{pid:02X}" + ("00" if mode == 2 else "")


def supported_pids(elm, mode=1, timeout_ms=5000, deadline=None, clock=None):
    """PIDs anunciados pelos bitmaps. Cada pedido usa o menor entre timeout_ms e o que resta do deadline
    (ns monotonico). So aceita bitmap de resposta completa e com eco."""
    import time
    clock = clock or time.monotonic_ns
    pids, base = set(), 0
    while True:
        t = timeout_ms if deadline is None else min(timeout_ms, (deadline - clock()) // 1_000_000)
        if t <= 0:
            break
        q = elm.request(_cmd(mode, base), t)
        if q.status == QueryStatus.TRANSPORT_ERROR:
            raise TransportError(q.error or "porta")
        if not q.ok:
            break
        data = first_ecu(q.responses, 0x40 + mode)
        if not data or len(data) < 2 or data[1] != base or (mode == 2 and (len(data) < 3 or data[2] != 0)):
            break
        bits = data[2:6] if mode == 1 else data[3:7]
        if len(bits) < 4:
            break
        mask = int.from_bytes(bytes(bits), "big")
        for i in range(32):
            if mask & (1 << (31 - i)):
                pids.add(base + i + 1)
        if base + 0x20 not in pids or base >= 0xC0:
            break
        base += 0x20
    return sorted(p for p in pids if p % 0x20 != 0)


def query_pid(elm, pid, mode=1, timeout_ms=5000, expected_rx=None):
    """Le um PID devolvendo tambem o motivo quando nao ha valor (NO DATA, timeout, NRC...)."""
    q = elm.request(_cmd(mode, pid), timeout_ms, expected_rx, frames=1 if mode == 1 and elm.speed.count_hint else None)
    if not q.ok:
        return PidResult(q)
    resp = {k: v for k, v in q.responses.items() if expected_rx is None or k == expected_rx}
    data = first_ecu(resp, 0x40 + mode)
    if data is None or len(data) < 2 or data[1] != pid or (mode == 2 and (len(data) < 3 or data[2] != 0)):
        return PidResult(q.with_status(QueryStatus.UNEXPECTED_RESPONSE, q.raw))
    r = decode_pid(pid, data[2:] if mode == 1 else data[3:])
    if r is None:
        return PidResult(q.with_status(QueryStatus.PARSE_ERROR, f"resposta curta: {q.raw}"))
    return PidResult(q, r)


def read_pid(elm, pid, mode=1):
    return query_pid(elm, pid, mode).reading


def dtc_to_str(b1, b2):
    return f"{'PCBU'[b1 >> 6]}{(b1 >> 4) & 3}{b1 & 0x0F:X}{b2:02X}"


def _codes(body):
    return [dtc_to_str(body[i], body[i + 1]) for i in range(0, len(body) - 1, 2) if body[i] or body[i + 1]]


def read_dtcs(elm, mode):
    result = {}
    for ecu, data in elm.query(f"{mode:02X}").items():
        if not data or data[0] != 0x40 + mode:
            continue
        result[ecu] = _codes(data[2:] if elm.is_can else data[1:])   # no CAN vem um byte com a quantidade
    return result


@dataclass
class DtcRead:
    mode: str
    ecu: str
    status: QueryStatus
    codes: list
    raw: str
    error: str = None


DTC_MODES = ("03", "07", "0A", "0101", "0202")   # so leitura: o modo 04 (apagar) nunca esta aqui


def dtc_read(elm, mode, timeout_ms=1500):
    """Um item da foto de falhas, validando prompt, servico, eco do PID e contagem de codigos.
    Resposta incompleta ou inconsistente nunca vira 'nenhuma falha'."""
    q = elm.request("020200" if mode == "0202" else mode, timeout_ms)
    if q.status == QueryStatus.TRANSPORT_ERROR:
        raise TransportError(q.error or "porta")
    if not q.ok:
        return [DtcRead(mode, "", q.status, [], q.raw, q.error)]
    sid = int(mode[:2], 16) + 0x40
    out = []
    for ecu, data in q.responses.items():
        if not data or data[0] != sid:
            continue

        def bad(why):
            return DtcRead(mode, ecu, QueryStatus.PARSE_ERROR, [], q.raw, why)
        if mode == "0101":
            if len(data) < 6 or data[1] != 0x01:
                out.append(bad("resposta curta ou de outro PID"))
            else:
                out.append(DtcRead(mode, ecu, QueryStatus.OK,
                                   [f"MIL {'acesa' if data[2] & 0x80 else 'apagada'}, {data[2] & 0x7F} código(s)"], q.raw))
        elif mode == "0202":
            if len(data) < 5 or data[1] != 0x02 or data[2] != 0x00:
                out.append(bad("resposta curta ou de outro PID"))
            else:
                codes = [] if data[3] == 0 and data[4] == 0 else [f"freeze frame: {dtc_to_str(data[3], data[4])}"]
                out.append(DtcRead(mode, ecu, QueryStatus.OK, codes, q.raw))
        elif elm.is_can:
            count = data[1] if len(data) > 1 else None
            body = data[2:]
            if count is None or len(body) < 2 * count:
                out.append(bad(f"contagem de códigos ({count}) maior que os bytes recebidos"))
            else:
                out.append(DtcRead(mode, ecu, QueryStatus.OK, _codes(body[:2 * count]), q.raw))
        else:
            out.append(DtcRead(mode, ecu, QueryStatus.OK, _codes(data[1:]), q.raw))
    if not out:
        out.append(DtcRead(mode, "", QueryStatus.UNEXPECTED_RESPONSE, [], q.raw, "sem resposta positiva do serviço"))
    return out


# falhas proprias de modulos Renault (so leitura, sem abrir sessao de diagnostico): rotulo -> pedido, resposta
FAULT_MODULES = {"INJ": ("7E0", "7E8"), "UCH": ("745", "765")}


def module_dtc_read(elm, label, timeout_ms=600):
    """Falhas de um modulo (19/17/18), com o status de cada pedido: sem resposta nunca vira "nenhuma falha".
    Muda o cabecalho; quem chama restaura."""
    tx, rx = FAULT_MODULES[label]
    a, b = elm.send("ATSH" + tx), elm.send("ATCRA" + rx)
    if not (any(l.upper() == "OK" for l in a) and any(l.upper() == "OK" for l in b)):
        return [DtcRead(label, rx, QueryStatus.ADAPTER_ERROR, [], " ".join(a + b), f"cabeçalho {tx} não confirmado")]
    out = []
    for req, pos in (("1902FF", 0x59), ("17FF00", 0x57), ("1800FF00", 0x58), ("1902AF", 0x59)):
        q = elm.request(req, timeout_ms, rx)
        if q.status == QueryStatus.TRANSPORT_ERROR:
            raise TransportError(q.error or "porta")
        d = q.responses.get(rx, [])
        head, size = (3, 4) if pos == 0x59 else (2, 3)
        if q.ok and len(d) >= head and d[0] == pos and (len(d) - head) % size == 0:
            codes = []
            for i in range(head, len(d), size):
                extra = f"-{d[i + 2]:02X} (st {d[i + 3]:02X})" if size == 4 else f" (st {d[i + 2]:02X})"
                codes.append(dtc_to_str(d[i], d[i + 1]) + extra)
            return out + [DtcRead(f"{label} {req}", rx, QueryStatus.OK, codes, q.raw)]
        out.append(DtcRead(f"{label} {req}", rx, QueryStatus.PARSE_ERROR if q.ok else q.status, [], q.raw, q.error))
        if len(out) == 2 and all(r.status == QueryStatus.NO_DATA for r in out):
            break  # modulo mudo: nao gasta o tempo da falha
    return out


def dtc_snapshot(elm, timeout_ms=1500):
    """Foto das falhas OBD (somente leitura: 03, 07, 0A, 0101 e 0202). Nunca usa o modo 04."""
    out = []
    for m in DTC_MODES:
        out += dtc_read(elm, m, timeout_ms)
    return out


ALIVE, NEGATIVE, NO_ANSWER, INVALID, ADAPTER = "ALIVE", "NEGATIVE", "NO_ANSWER", "INVALID", "ADAPTER"


def probe_ecu(elm, timeout_ms, expected_rx):
    """Confirma com 0100: so conta como viva uma resposta completa da origem certa com eco 41 00 e bitmap;
    NRC da origem certa prova que a central responde (sem dados)."""
    q = elm.request("0100", timeout_ms, expected_rx)
    if q.status == QueryStatus.OK:
        rel = [v for k, v in q.responses.items() if expected_rx is None or k == expected_rx]
        kind = ALIVE if any(len(v) >= 6 and v[0] == 0x41 and v[1] == 0x00 for v in rel) else INVALID
    elif q.status == QueryStatus.NEGATIVE_RESPONSE:
        kind = NEGATIVE
    elif q.status in (QueryStatus.NO_DATA, QueryStatus.BUS_ERROR):
        kind = NO_ANSWER
    elif q.status in (QueryStatus.PARSE_ERROR, QueryStatus.UNEXPECTED_RESPONSE):
        kind = INVALID
    else:
        kind = ADAPTER
    return kind, q


def read_vin(elm, timeout_ms=5000):
    """VIN pelo 0902, so com resposta completa e eco certo."""
    q = elm.request("0902", timeout_ms)
    if not q.ok:
        return None
    data = first_ecu(q.responses, 0x49)
    if not data or len(data) < 3 or data[1] != 0x02:
        return None
    chars = bytes(b for b in data[3:] if 32 < b < 127).decode("ascii", "ignore")
    return chars[-17:] if len(chars) >= 17 else chars or None


def query_renault(elm, did, timeout_ms=1500):
    """Le um DID Renault (servico 22) na injecao. Precisa de select_renault antes."""
    did = did.upper()
    q = elm.request("22" + did, timeout_ms, RENAULT_RX, frames=1 if elm.speed.count_hint else None)
    if not q.ok:
        return DidResult(did, q)
    d = q.responses.get(RENAULT_RX, [])
    if len(d) < 4 or d[0] != 0x62 or f"{d[1]:02X}{d[2]:02X}" != did:
        return DidResult(did, q.with_status(QueryStatus.UNEXPECTED_RESPONSE, q.raw))
    return DidResult(did, q, _decode_did(did, d[3:]))


def _decode_did(did, payload):
    values = {}
    for sig in RENAULT_BY_DID.get(did, []):
        v = sig.decode(payload)
        if v is not None:
            values[sig] = v
    return values


def did_length(r):
    """Bytes de dados que a central mandou para o DID (sem o eco 62 DID DID)."""
    return len(r.query.responses.get(RENAULT_RX, [])) - 3


def query_renault_multi(elm, dids, lengths, timeout_ms=1500, hint=None, retry_plain=True):
    """Le varios DIDs num pedido so. lengths = tamanho de cada um, aprendido na leitura individual. So aceita a resposta
    com todos os DIDs, na ordem pedida e com o tamanho exato; senao devolve None e quem chamou le um por um."""
    if hint is None:
        hint = elm.speed.multi_hint
    total = 1 + sum(2 + lengths[d] for d in dids)
    frames = 1 if total <= 7 else 1 + total // 7
    q = elm.request("22" + "".join(dids), timeout_ms, RENAULT_RX, frames if hint else None, retry_plain)
    if q.status == QueryStatus.TRANSPORT_ERROR:
        return [DidResult(d, q) for d in dids]
    d = q.responses.get(RENAULT_RX, [])
    if not q.ok or len(d) != total or d[0] != 0x62:
        return None
    out, i = [], 1
    for did in dids:
        if f"{d[i]:02X}{d[i + 1]:02X}" != did.upper():
            return None
        end = i + 2 + lengths[did]
        out.append(DidResult(did, q, _decode_did(did, d[i + 2:end])))
        i = end
    return out


def select_renault(elm):
    """Aponta o adaptador para a injecao (7E0 -> 7E8). False se o ELM327 nao confirmou com OK."""
    a = elm.send("ATSH" + RENAULT_TX)
    b = elm.send("ATCRA" + RENAULT_RX)
    return any(l.upper() == "OK" for l in a) and any(l.upper() == "OK" for l in b)


def reset_headers(elm):
    """Volta ao cabecalho funcional padrao. So em CAN; ATSH7DF so em CAN 11 bits."""
    if not elm.is_can:
        return
    elm.send("ATAR")
    if elm.is_can11:
        elm.send("ATSH7DF")
