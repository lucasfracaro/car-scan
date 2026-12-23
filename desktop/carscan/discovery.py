"""Preparacao (descoberta das capacidades da central) e cache (mesma logica do Discovery.kt)."""
import hashlib
import os
import time
from dataclasses import dataclass, field

from . import obd
from .elm import QueryStatus, TransportError
from .session import iso, read_props, write_props

CRANK_PIDS = (0x0C, 0x42, 0x05, 0x0F)
CRANK_DIDS = ("2016", "2014", "2161", "2162", "2005", "200E", "2010", "281C", "2021", "2022", "2008", "FD8B",
              "202D", "2804", "2048", "2862", "2882")
# identifica o catalogo inteiro (DIDs, posicao, escala, unidade), para invalidar caches velhos
CATALOG = "v2-" + hashlib.sha1((",".join(CRANK_DIDS) + "|" + ";".join(
    f"{x.did},{x.bix},{x.len},{x.mul},{x.div},{x.add},{x.sign},{x.unit}" for x in obd.RENAULT_SIGNALS)).encode()).hexdigest()[:8]


@dataclass
class Capabilities:
    protocol: str
    pids: set
    dids: list
    failed: dict = field(default_factory=dict)
    vin: str = None
    saved_at: str = ""
    catalog: str = CATALOG
    aborted: bool = False
    ecu: str = ""   # assinatura da central (resposta ao 0100)

    @staticmethod
    def minimal(protocol):
        """So rotacao e tensao do adaptador, sem descoberta (captura armada na hora)."""
        return Capabilities(protocol, {0x0C}, [], {}, None, "", CATALOG, True)


def run(elm, timeout_ms=400, budget_ms=8000, read_vin=False, full=False, clock=time.monotonic_ns,
        keep_going=lambda: True):
    """Testa PIDs e DIDs com prazo total. Cada pedido usa o menor entre timeout_ms e o que resta;
    o que sobrar fica NAO_TESTADO (tambem quando keep_going() fica falso). Um DID so entra se trouxer todos os bytes dos seus sinais."""
    deadline = clock() + budget_ms * 1_000_000

    def left():
        return (deadline - clock()) // 1_000_000

    def t():
        return max(min(timeout_ms, left()), 1)

    aborted = False
    pids = set(obd.supported_pids(elm, timeout_ms=timeout_ms, deadline=deadline, clock=clock))
    if 0x42 not in pids and left() > 0:
        r = obd.query_pid(elm, 0x42, timeout_ms=t())
        if r.status == QueryStatus.TRANSPORT_ERROR:
            raise TransportError(r.query.error or "porta")
        if r.status == QueryStatus.OK:
            pids.add(0x42)
    vin = None
    if read_vin and left() > 300:
        try:
            vin = obd.read_vin(elm, t())
        except Exception:
            vin = None
    ok, failed = [], {}
    if elm.is_can11:
        cands = list(dict.fromkeys(list(CRANK_DIDS) + sorted(obd.RENAULT_BY_DID))) if full else list(CRANK_DIDS)
        if left() <= 0:
            for d in cands:
                failed[d] = "NAO_TESTADO"
            aborted = True
        elif not obd.select_renault(elm):
            failed["ATSH/ATCRA"] = "adaptador não confirmou o cabeçalho"
        for did in cands:
            if did in failed:
                continue
            if left() <= 0 or not keep_going():
                failed[did] = "NAO_TESTADO"
                aborted = True
                continue
            r = obd.query_renault(elm, did, t())
            if r.status == QueryStatus.TRANSPORT_ERROR:
                raise TransportError(r.query.error or "porta")
            sigs = obd.RENAULT_BY_DID.get(did, [])
            if r.status == QueryStatus.OK and all(s in r.values for s in sigs):
                ok.append(did)
            elif r.status == QueryStatus.OK:
                failed[did] = f"PARSE_ERROR resposta curta ({r.query.raw})"
            else:
                failed[did] = str(r.status) + (f" {r.query.error}" if r.query.error else "")
    elif elm.is_can:
        failed["DIDs"] = f"protocolo {elm.protocol} não é CAN 11 bits: sinais Renault 7E0/7E8 indisponíveis"
    return Capabilities(elm.protocol, pids, ok, failed, vin, iso(int(time.time() * 1000)), CATALOG, aborted, elm.ecu_signature)


SLOT_CRANK = "partida"
SLOT_FULL = "completo"


class DiscoveryCache:
    """Capacidades por protocolo e tipo. Resultado abortado ou com menos sinais nao apaga o ultimo bom."""

    def __init__(self, path):
        self.path = path

    @staticmethod
    def _prefix(protocol, slot):
        return f"p{protocol}." if slot == SLOT_CRANK else f"p{protocol}.{slot}."

    def _load(self):
        return read_props(self.path) if os.path.exists(self.path) else {}

    def save(self, c, slot=SLOT_CRANK, force=False):
        """False se o resultado foi guardado so como 'ultima tentativa' (pior que o atual)."""
        cur = self.get(c.protocol, slot)
        same_ecu = cur is not None and (not cur.ecu or not c.ecu or cur.ecu == c.ecu)
        # nunca troca um conjunto bom por outro que nao terminou ou nao contem todos os sinais do atual
        worse = cur is not None and same_ecu and cur.catalog == c.catalog and (
            c.aborted or not set(cur.dids) <= set(c.dids) or not set(cur.pids) <= set(c.pids))
        p = self._load()
        k = self._prefix(c.protocol, slot) + ("last." if worse and not force else "")
        p[k + "pids"] = ",".join(f"{x:02X}" for x in sorted(c.pids))
        p[k + "dids"] = ",".join(c.dids)
        p[k + "failed"] = ";".join(f"{a}={b.replace(';', ',')}" for a, b in c.failed.items())
        p[k + "vin"] = c.vin or ""
        p[k + "saved"] = c.saved_at
        p[k + "catalog"] = c.catalog
        p[k + "aborted"] = "true" if c.aborted else "false"
        p[k + "ecu"] = c.ecu
        d = os.path.dirname(os.path.abspath(self.path))
        os.makedirs(d, exist_ok=True)
        write_props(self.path, p)
        return not (worse and not force)

    def get(self, protocol, slot=SLOT_CRANK, ecu=""):
        """Ultimo resultado bom; None se nao houver, se for de outro catalogo ou de outra central (ecu)."""
        p = self._load()
        k = self._prefix(protocol, slot)
        saved = p.get(k + "saved")
        if saved is None or p.get(k + "catalog", "") != CATALOG:
            return None

        def lst(key):
            return [x for x in p.get(k + key, "").split(",") if x.strip()]
        failed = {}
        for item in p.get(k + "failed", "").split(";"):
            if "=" in item:
                a, b = item.split("=", 1)
                failed[a] = b
        c = Capabilities(protocol, {int(x, 16) for x in lst("pids")}, lst("dids"), failed,
                         p.get(k + "vin") or None, saved, CATALOG, p.get(k + "aborted") == "true", p.get(k + "ecu", ""))
        return c if not ecu or not c.ecu or c.ecu == ecu else None
