"""Preparacao (descoberta das capacidades da central) e cache (mesma logica do Discovery.kt)."""
import hashlib
import os
import time
from dataclasses import dataclass, field

from . import obd
from .elm import QueryStatus, TransportError
from .session import iso, read_props, write_props

CRANK_PIDS = (0x0C, 0x42, 0x05, 0x0F)
CRANK_DIDS = ("2016", "2014", "2161", "2162", "2005", "200E", "2010", "281C", "2021", "2022", "2008", "FD8B")
CATALOG = "v1-" + hashlib.sha1(",".join(list(CRANK_DIDS) + sorted(obd.RENAULT_BY_DID)).encode()).hexdigest()[:8]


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

    @staticmethod
    def minimal(protocol):
        """So rotacao e tensao do adaptador, sem descoberta (captura armada na hora)."""
        return Capabilities(protocol, {0x0C}, [], {}, None, "", CATALOG, True)


def run(elm, timeout_ms=400, budget_ms=8000, read_vin=False, full=False, clock=time.monotonic_ns):
    """Testa PIDs e DIDs com prazo total. Cada pedido usa o menor entre timeout_ms e o que resta;
    o que sobrar fica NAO_TESTADO. Um DID so entra se trouxer todos os bytes dos seus sinais."""
    deadline = clock() + budget_ms * 1_000_000

    def left():
        return (deadline - clock()) // 1_000_000

    def t():
        return max(min(timeout_ms, left()), 1)

    aborted = False
    pids = set(obd.supported_pids(elm, timeout_ms=t(), deadline=deadline, clock=clock))
    if 0x42 not in pids and left() > 0:
        r = obd.query_pid(elm, 0x42, timeout_ms=t())
        if r.status == QueryStatus.TRANSPORT_ERROR:
            raise TransportError(r.query.error or "porta")
        if r.status == QueryStatus.OK:
            pids.add(0x42)
    vin = None
    if read_vin and left() > 0:
        try:
            vin = obd.read_vin(elm)
        except Exception:
            vin = None
    ok, failed = [], {}
    if elm.is_can11:
        if not obd.select_renault(elm):
            failed["ATSH/ATCRA"] = "adaptador não confirmou o cabeçalho"
        cands = list(dict.fromkeys(list(CRANK_DIDS) + sorted(obd.RENAULT_BY_DID))) if full else list(CRANK_DIDS)
        for did in cands:
            if left() <= 0:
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
    return Capabilities(elm.protocol, pids, ok, failed, vin, iso(int(time.time() * 1000)), CATALOG, aborted)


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
        worse = cur is not None and cur.catalog == c.catalog and (
            c.aborted or len(c.dids) < len(cur.dids) or len(c.pids) < len(cur.pids))
        p = self._load()
        k = self._prefix(c.protocol, slot) + ("last." if worse and not force else "")
        p[k + "pids"] = ",".join(f"{x:02X}" for x in sorted(c.pids))
        p[k + "dids"] = ",".join(c.dids)
        p[k + "failed"] = ";".join(f"{a}={b.replace(';', ',')}" for a, b in c.failed.items())
        p[k + "vin"] = c.vin or ""
        p[k + "saved"] = c.saved_at
        p[k + "catalog"] = c.catalog
        p[k + "aborted"] = "true" if c.aborted else "false"
        d = os.path.dirname(os.path.abspath(self.path))
        os.makedirs(d, exist_ok=True)
        write_props(self.path, p)
        return not (worse and not force)

    def get(self, protocol, slot=SLOT_CRANK):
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
        return Capabilities(protocol, {int(x, 16) for x in lst("pids")}, lst("dids"), failed,
                            p.get(k + "vin") or None, saved, CATALOG, p.get(k + "aborted") == "true")
