"""Leitura rapida: mede qual forma de perguntar e a mais rapida neste adaptador e nesta central (FastRead.kt)."""
from .elm import QueryStatus, ReadSpeed, TransportError
from . import obd

GROUP = 3       # 3 DIDs = 7 bytes, o maximo que cabe num quadro CAN unico de pedido
SAMPLES = 6
GAIN = 0.9      # um atalho so entra se for pelo menos 10% mais rapido


def _check(q):
    if q.status == QueryStatus.TRANSPORT_ERROR:
        raise TransportError(q.error or "porta")
    return q


def measure(elm, timeout_ms=1000):
    """Um atalho so entra se TODAS as respostas do teste vierem completas, com o eco certo, e mais rapidas. Clones que
    nao aceitam respondem "?" ou cortam a resposta, e ai a leitura continua comum. Deixa o cabecalho em 7E0/7E8."""
    from .discovery import CRANK_DIDS
    elm.speed = ReadSpeed()

    def done(s):
        elm.speed = s
        return s

    if not elm.is_can11:
        return done(ReadSpeed(measured=True, note="leitura comum: atalhos só em CAN 11 bits"))
    if not obd.select_renault(elm):
        return done(ReadSpeed(measured=True, note="leitura comum: o adaptador não confirmou o cabeçalho 7E0"))

    # aprende o tamanho da resposta de cada DID (necessario para separar varios no mesmo pedido)
    lengths = {}
    for tried, did in enumerate(CRANK_DIDS):
        if len(lengths) == SAMPLES or (tried >= 3 and not lengths):
            break
        r = obd.query_renault(elm, did, timeout_ms)
        _check(r.query)
        if r.status == QueryStatus.OK:
            lengths[did] = obd.did_length(r)
    dids = list(lengths)
    if len(dids) >= GROUP:
        singles = ["22" + d for d in dids]
    else:
        singles = [c for c in ("010C", "0105", "010F") if _check(elm.request(c, timeout_ms, obd.RENAULT_RX)).ok]
    if not singles:
        return done(ReadSpeed(note="não medida: a central não respondeu"))

    def lap(frames):
        """Uma volta de pedidos simples: (todos validos, ns por sinal)."""
        ok, ns = True, 0
        for cmd in singles:
            q = _check(elm.request(cmd, timeout_ms, obd.RENAULT_RX, frames=frames, retry_plain=False))
            d = q.responses.get(obd.RENAULT_RX, [])
            echo = list(bytes.fromhex(cmd[2:]))
            ok = ok and q.ok and len(d) > len(echo) + 1 and list(d[1:1 + len(echo)]) == echo
            if q.exchange:
                ns += q.exchange.finished_ns - q.exchange.started_ns
        return ok, ns / len(singles)

    plain_ok, plain = lap(None)
    hint_ok, hinted = lap(1)
    count_hint = plain_ok and hint_ok and hinted < plain * GAIN
    best = hinted if count_hint else plain
    multi = multi_hint = False
    groups = [dids[i:i + GROUP] for i in range(0, len(dids) - GROUP + 1, GROUP)]
    if groups:
        def multi_lap(hint):
            t0 = elm.clock()
            for g in groups:
                rs = obd.query_renault_multi(elm, g, lengths, timeout_ms, hint, retry_plain=False)
                if rs is None:
                    return None
                for r in rs:
                    _check(r.query)
            return (elm.clock() - t0) / (len(groups) * GROUP)
        m = multi_lap(False)
        if m is not None:
            h = multi_lap(True)
            multi_hint = h is not None and h < m * GAIN
            t = h if multi_hint else m
            multi = t < best * GAIN
            if multi:
                best = t
            else:
                multi_hint = False
    how = [x for x, on in (("sem espera extra", count_hint), (f"{GROUP} sinais por pedido", multi)) if on]
    if how:
        note = f"leitura rápida ({', '.join(how)}): {best / 1e6:.0f} ms por sinal, antes {plain / 1e6:.0f} ms"
    else:
        note = (f"leitura comum, {plain / 1e6:.0f} ms por sinal (este adaptador ou a central não aceitou os atalhos, "
                "ou eles não ajudaram)")
    return done(ReadSpeed(count_hint, multi, multi_hint, True, note))
