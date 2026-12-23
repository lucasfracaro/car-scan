"""Modo Partida / vigia (mesma logica do CrankCapture.kt). Somente leitura."""
import time
from collections import Counter
from dataclasses import dataclass, field, replace

from . import fast_read, obd, spin
from .elm import QueryStatus, TransportError
from .obd import RENAULT_BY_DID, fmt
from .session import Cell, Column, Outcome, iso


@dataclass
class RpmPoint:
    ms: int
    attempt: str
    status: QueryStatus
    rpm: float
    boundary: bool = False


@dataclass
class VoltPoint:
    ms: int
    attempt: str
    volts: float


@dataclass
class SigPoint:
    ms: int
    attempt: str
    value: float


@dataclass
class Silence:
    start_ms: int
    end_ms: int = None
    attempts: frozenset = frozenset()


@dataclass
class Channel:
    key: str
    period_ms: int
    pid: int = None
    did: str = None

    @property
    def is_adapter_voltage(self):
        return self.pid is None and self.did is None


PID_COLUMNS = {
    0x0C: Column("rpm", "Rotação", "rpm"),
    0x42: Column("tensao_ecu", "Tensão ECU 0142", "V"),
    0x05: Column("temp_agua", "Temp. água", "°C"),
    0x0F: Column("temp_ar", "Temp. ar", "°C"),
}
ADAPTER_COLUMN = Column("tensao_adaptador", "Tensão adaptador ATRV", "V")
PERIODS = {
    "ATRV": 250, "0142": 250,
    "2016": 300, "2014": 300,
    "2161": 500, "2162": 500, "2005": 500,
    "200E": 1000, "2010": 1000, "281C": 1000,
    "2021": 2000, "2022": 2000,
    "0105": 5000, "010F": 5000,
    "2008": 10000, "FD8B": 10000,
}
# Perfil completo, pelo que os sinais fizeram nas gravacoes do carro (dez/2026): sincronismo, bomba e estado do motor
# mudam em instantes; contadores, adaptacoes e batentes nao mudaram em minutos. O resto usa OTHER_FULL_MS.
FULL_PERIODS = {k: ms for ms, keys in {
    500: "2016 2014 2161 281C 2010",
    1000: "ATRV 0142 2162 2005 202D 2804 2048 2862 2882 2885 FDE5",
    1500: "2004 240B 2449 202E 2807 2414 2003",
    3000: "244A 2031 2030 2033 2246 284D 284E 2850 2059 2025 2C04 200E 2099 2822 2021 2022 2887 0103 0106 0107",
    60_000: "2036 2047 206D 209A 20DC 210E 2156 215B 215D 218D 222D 2241 2457 245D 2493 2494 24C4 24C9 281B 2841 2842 "
            "2843 2844 2847 2848 2849 284A 2851 2852 2873 2881 28B1 2C03 F423 0121 0131",
}.items() for k in keys.split()}
OTHER_FULL_MS = 10_000
# perfil completo: pedidos entre duas leituras de RPM (cada linha de dados.csv junta esses pedidos)
READS_PER_ROW = 4


def period(key, full=False):
    return FULL_PERIODS.get(key, OTHER_FULL_MS) if full else PERIODS.get(key, 2000)


def profile_pids(caps, full):
    base = [p for p in (0x42, 0x05, 0x0F) if p in caps.pids or (not caps.pids and p != 0x42)]
    if not full:
        return base
    return base + sorted(p for p in caps.pids if p != 0x0C and p not in base and (p in obd.PIDS or p == 0x03))


def channels(caps, full=False):
    out = [Channel("ATRV", period("ATRV", full))]
    for pid in profile_pids(caps, full):
        k = f"01{pid:02X}"
        out.append(Channel(k, period(k, full), pid=pid))
    for did in caps.dids:
        out.append(Channel(did, period(did, full), did=did))
    return sorted(out, key=lambda c: c.period_ms)


# Durante o giro: so tensao, sincronismo e bomba, alem da RPM em todo ciclo; e, mais espacados, os dois candidatos.
FOCUS_PERIODS = {"2016": 200, "2014": 200, "281C": 200, "ATRV": 300, "2005": 300, "202D": 1000, "2804": 1000}
# Depois de um giro que nao pegou, nesta ordem: o que pode sumir ao desligar a chave primeiro. So leitura.
FAILED_SPIN_MODES = ("07", "03", "UCH", "INJ", "0101", "0202")


def focus_channels(caps):
    out = [replace(c, period_ms=FOCUS_PERIODS[c.key]) for c in channels(caps) if c.key in FOCUS_PERIODS]
    if 0x42 in caps.pids and all(c.key != "2005" for c in out):
        out.append(Channel("0142", 300, pid=0x42))  # sem a tensao da ECU pelo 2005, usa o PID padrao
    return out


def pid_column(pid):
    if pid in PID_COLUMNS:
        return PID_COLUMNS[pid]
    p = obd.PIDS.get(pid)
    name = p[0] if p else ("Sistema combustivel" if pid == 0x03 else f"01{pid:02X}")
    return Column(f"pid_01{pid:02X}", name, p[1] if p else "")


def sig_id(sig):
    return f"did_{sig.did}_{sig.bix}_{sig.len}"


def columns(caps, full=False):
    cols = [ADAPTER_COLUMN, PID_COLUMNS[0x0C]]
    cols += [pid_column(p) for p in profile_pids(caps, full)]
    for did in caps.dids:
        cols += [Column(sig_id(s), s.name, s.unit) for s in RENAULT_BY_DID.get(did, [])]
    return cols


@dataclass
class CrankReport:
    cycles: int
    duration_ms: int
    end_reason: str
    complete: bool
    rpm: list            # leituras de RPM dentro de tentativas (as de fora entram so nos totais)
    volts: list          # ATRV dentro de tentativas
    ecu_volts: list      # 0142 dentro de tentativas
    sync_states: dict    # valores distintos de cada sinal de sincronismo
    loss_counter: list   # contador de perdas: primeiro valor e cada mudanca
    attempts: list
    silences: list
    reconnects: int
    channel_reads: dict
    rpm_total: int = None
    rpm_ok: int = None
    rpm_max_gap_ms: int = None
    volts_min: VoltPoint = None
    ecu_volts_min: VoltPoint = None
    attempt_coverage: dict = field(default_factory=dict)
    segmented: bool = False
    spins: list = field(default_factory=list)   # texto de cada giro reconhecido (ver spin.lines)

    def __post_init__(self):
        if self.rpm_total is None:
            self.rpm_total = len(self.rpm)
        if self.rpm_ok is None:
            self.rpm_ok = sum(1 for p in self.rpm if p.status == QueryStatus.OK and p.rpm is not None)
        if self.volts_min is None and self.volts:
            self.volts_min = min(self.volts, key=lambda p: p.volts)
        if self.ecu_volts_min is None and self.ecu_volts:
            self.ecu_volts_min = min(self.ecu_volts, key=lambda p: p.volts)

    def summary(self):
        return summarize(self)


@dataclass
class CrankTiming:
    pid_timeout_ms: int = 1000
    did_timeout_ms: int = 1000
    silent_after: int = 3
    silent_poll_ms: int = 250
    silent_poll_slow_ms: int = None      # depois de silent_slow_after_ms de silencio, consulta mais devagar
    silent_slow_after_ms: int = 120_000
    silent_probe_ms: int = 2_000          # com a ECU em silencio, reconfirma com 0100 (pode voltar antes do 010C)
    reconnect_delays_ms: tuple = (1000, 3000, 10000)
    max_backoff_ms: int = 30000
    close_after_silence_ms: int = None
    max_segment_ms: int = None           # gravacao longa: novo segmento fora de tentativa
    dtc_after_ok_cycles: int = 3         # fotos de falhas so com a ECU respondendo estavel
    dtc_timeout_ms: int = 1000


class _TransportLost(Exception):
    pass


class _ChannelState:
    def __init__(self):
        self.last_ms = None
        self.fails = 0
        self.reads = 0


class _DtcJob:
    def __init__(self, label, modes=obd.DTC_MODES, urgent=False):
        self.label = label
        self.modes = list(modes)
        self.urgent = urgent   # giro que nao pegou: le ja, com a chave ainda ligada, sem esperar motor estavel
        self.reads = []


class CrankCapture:
    """Le RPM em todo ciclo e os demais sinais intercalados por prioridade, gravando tudo em disco.
    Com full, usa o perfil completo so com o motor funcionando estavel e fora de tentativa; na partida, sem
    resposta ou com rotacao instavel, volta ao perfil enxuto. Tolera a ECU sumir e a porta cair.
    Com complete (modo Renault, o padrao), o perfil completo vale o tempo todo, tambem com o motor parado; so durante
    o giro (marcado, ou reconhecido por spin.SpinWatch) le so o essencial (focus_channels).
    Em todos os modos, um giro que nao pega dispara na hora a leitura de falhas da injecao e da UCH."""

    def __init__(self, elm, session, caps, timing=None, reconnect=None, sleep=None, full=False, dtc_snapshots=False,
                 better_profile=None, complete=False, good_start=None, on_spin=lambda s, l: None):
        self.elm = elm
        self.session = session
        self.caps = caps
        self.timing = timing or CrankTiming()
        self.reconnect = reconnect
        self.sleep = sleep or (lambda ms: time.sleep(ms / 1000))
        self.full = full
        self.dtc_snapshots = dtc_snapshots
        # DIDs da preparacao suspensos: a reconexao achou outra ECU (identificacao diferente da preparacao)
        self.dids_suspended = False
        # gravacao automatica: confirma a identidade da central durante a captura quando ela nao estava confirmada no
        # inicio; os DIDs da preparacao esperam a confirmacao; better_profile(elm) True = ha perfil preparado para a
        # central identificada, e a sessao fecha fora de tentativa para a proxima usa-lo
        self.better_profile = better_profile
        self.identity_pending = better_profile is not None and not (caps.ecu and caps.ecu == elm.ecu_signature)
        self.dids_pending = self.identity_pending and bool(caps.dids)
        self._last_identity_check = None
        self.restart_for_profile = False
        self._last_probe_ms = 0
        self._last_protocol_check = None
        lean_caps = replace(caps, dids=[d for d in caps.dids if d in _crank_dids()])
        self.lean = channels(lean_caps, False)
        self.complete = complete
        self.full_channels = channels(caps, True) if full or complete else self.lean
        self.channels = self.full_channels
        self.use_full = complete
        self.latest = {}          # ultima leitura de cada coluna (celula, ms), para a tela
        self.did_length = {}      # bytes de cada DID: sem isso ele nao entra num pedido de varios
        self.multi_fails = 0
        self.focus_channels = focus_channels(lean_caps)
        self.focus = False
        self.good_start = good_start    # ultima partida boa, para comparar com um giro que nao pega
        self.on_spin = on_spin          # ao fim de cada giro, e de novo quando as falhas dele forem lidas
        self.spin_watch = spin.SpinWatch()
        self.spin_lines = []
        self.last_spin = []
        self._failed_spin = None
        self.rpm, self.volts, self.ecu_volts, self.loss, self.silences = [], [], [], [], []
        self.rpm_total = self.rpm_ok = 0
        self.last_ok_rpm_ms = None
        self.max_gap = None
        self.volts_min = self.ecu_volts_min = None
        self.sync = {}
        self.coverage = {}
        self.reconnects = 0
        self.no_answer = 0
        self.timeouts = 0
        self.silent = False
        self.rpm_unavailable_logged = False
        self.lost_confirmed = set()
        self.last_silence_end = None
        self.last_loss = None
        self.stable_since = None
        self.ok_streak = 0
        self.dtc_jobs = []
        self.last_attempt_seen = None
        self.state = {c.key: _ChannelState() for c in self.full_channels + self.lean}
        self.start_ms = session.elapsed_ms()

    @property
    def rx(self):
        return obd.RENAULT_RX if self.elm.is_can11 else None

    def _effective_period(self, ch):
        s = self.state[ch.key]
        if s.fails < 3:
            return ch.period_ms
        factor = 1 << min(s.fails - 2, 8)
        return min(ch.period_ms * factor, max(self.timing.max_backoff_ms, ch.period_ms))

    def _pick_due(self, chs, now, accept=lambda c: True):
        """Canal mais atrasado; o ainda nao lido conta como lido um periodo antes do inicio (sem furar a fila)."""
        # perfil completo: sem nenhum vencido, adianta o mais proximo de vencer em vez de deixar o adaptador parado
        best, best_score = None, 0.0 if self.use_full or self.focus else 1.0
        for ch in chs:
            if not accept(ch):
                continue
            if (self.dids_suspended or self.dids_pending) and ch.did is not None:
                continue
            p = self._effective_period(ch)
            last = self.state[ch.key].last_ms
            if last is None:
                last = self.start_ms - p
            score = (now - last) / p
            if score > best_score or (best is None and score >= best_score):
                best, best_score = ch, score
        return best

    def _timed(self, read):
        before = self.session.attempt_id
        r = read()
        after = self.session.attempt_id
        return r, (before if before == after else (before or after)), before != after

    def _cover(self, attempt, key, ok):
        if attempt is None:
            return
        m = self.coverage.setdefault(attempt, {})
        a, b = m.get(key, (0, 0))
        m[key] = (a + (1 if ok else 0), b + 1)

    def _put(self, cells, cid, unit, q, value, attempt, boundary):
        self.session.sample(cid, unit, q.status, value, q, attempt, "FRONTEIRA_TENTATIVA" if boundary else "OK")
        cells[cid] = Cell(value, q.status)
        if q.status == QueryStatus.TRANSPORT_ERROR:
            raise _TransportLost(q.error or "porta")

    @staticmethod
    def _num(reading):
        if reading is None:
            return None
        v = reading[1]
        return float(v) if isinstance(v, (int, float)) and not isinstance(v, bool) else None

    @staticmethod
    def _add_volt(lst, p, mn):
        if p.attempt is not None:
            lst.append(p)
        return p if mn is None or p.volts < mn.volts else mn

    def _companions(self, first, chs, now, accept):
        """Sinais que cabem no mesmo pedido de first: DIDs de tamanho conhecido, pela mesma ordem de atraso."""
        group = [first]
        if not self.elm.speed.multi_did or first.did not in self.did_length:
            return group

        def fits(c):
            return c not in group and c.did is not None and c.did in self.did_length and self.state[c.key].fails == 0
        while len(group) < fast_read.GROUP:
            nxt = self._pick_due(chs, now, lambda c: fits(c) and accept(c)) or self._pick_due(chs, now, fits)
            if nxt is None:
                break
            group.append(nxt)
        return group

    def _read_next(self, chs, cells, line, accept=lambda c: True):
        """Le o canal mais atrasado (e, se a central aceitar, mais dois no mesmo pedido). None se nenhum venceu;
        senao, True se a leitura cruzou a marcacao de tentativa."""
        now = self.session.elapsed_ms()
        ch = self._pick_due(chs, now, accept)
        if ch is None:
            return None
        group = self._companions(ch, chs, now, accept)
        if len(group) > 1:
            rs, a, b = self._timed(lambda: obd.query_renault_multi(
                self.elm, [c.did for c in group], self.did_length, self.timing.did_timeout_ms))
            if rs is not None:
                self.multi_fails = 0
                for c, r in zip(group, rs):
                    st = self.state[c.key]
                    st.last_ms = now
                    st.reads += 1
                    st.fails = 0 if self._take_did(r, a, b, cells, line) else st.fails + 1
                return b
            self.multi_fails += 1
            if self.multi_fails >= 2:
                self.elm.speed = replace(self.elm.speed, multi_did=False, multi_hint=False)
                self.session.event("READ_SPEED", f"pedido de vários sinais falhou {self.multi_fails} vezes seguidas: "
                                                 "volta a um sinal por pedido")
        return self._read_channel(ch, cells, line)

    def _read_channel(self, ch, cells, line):
        """Le um canal; devolve True se a leitura cruzou a marcacao de tentativa."""
        st = self.state[ch.key]
        st.last_ms = self.session.elapsed_ms()
        st.reads += 1
        if ch.is_adapter_voltage:
            (q, v), a, b = self._timed(self.elm.adapter_voltage)
            success = q.ok
            self._cover(a, ch.key, success)
            if v is not None and not b:
                self.volts_min = self._add_volt(self.volts, VoltPoint(self.session.elapsed_ms(), a, v), self.volts_min)
            if v is not None:
                self.spin_watch.volts(v)
            line.append(f"  bat {fmt(v) if v is not None else q.status}")
            self._put(cells, ADAPTER_COLUMN.id, "V", q, v, a, b)
        elif ch.pid is not None:
            col = pid_column(ch.pid)
            r, a, b = self._timed(lambda: obd.query_pid(self.elm, ch.pid, timeout_ms=self.timing.pid_timeout_ms, expected_rx=self.rx))
            success = r.status == QueryStatus.OK
            self._cover(a, ch.key, success)
            value = self._num(r.reading)
            if ch.pid == 0x42 and value is not None and not b:
                self.ecu_volts_min = self._add_volt(self.ecu_volts, VoltPoint(self.session.elapsed_ms(), a, value), self.ecu_volts_min)
            if ch.pid == 0x42 and value is not None:
                self.spin_watch.ecu_volts(value)
            line.append(f"  {col.id} {fmt(r.reading[1]) if r.reading else r.status}")
            self._put(cells, col.id, col.unit, r.query, r.reading[1] if r.reading else None, a, b)
        else:
            did = ch.did
            r, a, b = self._timed(lambda: obd.query_renault(self.elm, did, self.timing.did_timeout_ms))
            success = self._take_did(r, a, b, cells, line)
            if success:
                self.did_length[did] = obd.did_length(r)
        st.fails = 0 if success else st.fails + 1
        return b

    def _take_did(self, r, a, b, cells, line):
        """Registra a leitura de um DID; devolve True se trouxe todos os sinais."""
        did = r.did
        sigs = RENAULT_BY_DID.get(did, [])
        success = r.status == QueryStatus.OK and all(x in r.values for x in sigs)
        self._cover(a, did, success)
        for sig in sigs:
            s = r.status_of(sig)
            x = r.values.get(sig)
            self.session.sample(sig_id(sig), sig.unit, s, x, r.query, a, "FRONTEIRA_TENTATIVA" if b else "OK")
            cells[sig_id(sig)] = Cell(x, s)
            line.append(f"\n   {sig.name}: {fmt(x) if x is not None else s} {sig.unit if x is not None else ''}")
            if x is not None:
                self.spin_watch.did(self.session.elapsed_ms(), did, x)
            if x is None or b:
                continue
            p = SigPoint(self.session.elapsed_ms(), a, x)
            if did in ("2016", "2014"):
                lst = self.sync.setdefault(sig.name, [])
                if all(q.value != x for q in lst):
                    lst.append(p)
            if did == "2162":
                prev = self.last_loss
                if prev is not None and x != prev:
                    self.session.event("SYNC_COUNTER_CHANGE", f"{fmt(prev)} -> {fmt(x)}" +
                                       (" (diminuiu: possível reinício da ECU ou estouro)" if x < prev else ""))
                if (prev is None or x != prev) and len(self.loss) < 1000:
                    self.loss.append(p)
                self.last_loss = x
        if r.status == QueryStatus.TRANSPORT_ERROR:
            raise _TransportLost(r.query.error or "porta")
        return success

    def _probe(self):
        self._last_probe_ms = self.session.elapsed_ms()
        kind, q = obd.probe_ecu(self.elm, self.timing.pid_timeout_ms, self.rx)
        if q.status == QueryStatus.TRANSPORT_ERROR:
            raise _TransportLost(q.error or "porta")
        return kind, q

    def _adapter_alive(self):
        q, v = self.elm.adapter_voltage()
        if q.status == QueryStatus.TRANSPORT_ERROR:
            raise _TransportLost(q.error or "porta")
        return q.ok, (f"ATRV {fmt(v)} V" if v is not None else f"ATRV {q.status}")

    def _watch_ecu(self, status, sent_in=None, crossed=False):
        """Estados separados: prova de ECU respondendo (RPM valida ou NRC da origem certa); neutro (resposta
        invalida, sem prompt, erro do adaptador); sem resposta (NO DATA, erro de barramento). Silencio so com
        0100 sem resposta E adaptador vivo (ATRV)."""
        now = self.session.elapsed_ms()
        if status in (QueryStatus.OK, QueryStatus.NEGATIVE_RESPONSE):
            self.no_answer = self.timeouts = 0
            if self.silent:
                self._end_silence(now, "voltou a responder ao 010C")
            if status != QueryStatus.OK and not self.rpm_unavailable_logged:
                self.rpm_unavailable_logged = True
                self.session.event("RPM_UNAVAILABLE", f"ECU respondeu ao 010C com recusa ({status}): ECU ativa, RPM indisponível")
            if status == QueryStatus.OK:
                self.rpm_unavailable_logged = False
            return
        if status in (QueryStatus.PARSE_ERROR, QueryStatus.UNEXPECTED_RESPONSE):
            self.no_answer = 0   # estado desconhecido: nao conta como ausencia (a contagem e de NO DATA seguidos)
            self.timeouts = 0
            self._check_protocol(now)
            if not self.rpm_unavailable_logged:
                self.rpm_unavailable_logged = True
                self.session.event("RPM_UNAVAILABLE", f"resposta inválida ao 010C ({status}): não prova que a ECU está ativa nem parada")
            return
        if status in (QueryStatus.TIMEOUT, QueryStatus.ADAPTER_ERROR):
            self.no_answer = 0
            self.timeouts += 1
            if self.timeouts == self.timing.silent_after:
                self.session.event("ADAPTER_UNRESPONSIVE", f"{self.timeouts} pedidos sem resposta do próprio adaptador "
                                   f"({status}): estado da ECU desconhecido")
            return
        if status in (QueryStatus.NO_DATA, QueryStatus.BUS_ERROR):
            self.no_answer += 1
            self.timeouts = 0
        else:
            return
        if not self.silent and self.no_answer >= self.timing.silent_after:
            kind, p = self._probe()
            if kind in (obd.ALIVE, obd.NEGATIVE):
                self.no_answer = 0
                if not self.rpm_unavailable_logged:
                    self.rpm_unavailable_logged = True
                    self.session.event("RPM_UNAVAILABLE", f"010C sem resposta, mas a ECU respondeu ao 0100 ({p.status}): ECU ativa, RPM indisponível")
                return
            if kind in (obd.INVALID, obd.ADAPTER):
                self.no_answer = 0
                if kind == obd.INVALID:
                    self._check_protocol(now)
                self.session.event("ECU_PROBE", f"0100 {p.status} [{p.raw}]: confirmação inconclusiva, silêncio não declarado")
                return
            alive, atrv = self._adapter_alive()
            if not alive:
                self.no_answer = 0
                self.session.event("ADAPTER_UNRESPONSIVE", f"010C e 0100 sem resposta e {atrv}: não dá para saber se a ECU parou")
                return
            self.silent = True
            self.silences.append(Silence(now))
            if self.session.attempt_id is None:
                self.session.event("ECU_SILENT", f"010C e 0100 sem resposta ({p.status}); adaptador ativo ({atrv}). "
                                   "Pode ser chave desligada: o programa não lê o estado da chave.")
        a = self.session.attempt_id
        if self.silent and a is not None and a not in self.lost_confirmed:
            # so atribui a perda a tentativa se o 010C sem resposta foi enviado E respondido dentro dela
            if crossed or sent_in != a:
                if now - self._last_probe_ms >= self.timing.silent_probe_ms:
                    self._recheck_silence(now)
            else:
                self._lost_during_attempt(a, status)
        elif self.silent and now - self._last_probe_ms >= self.timing.silent_probe_ms:
            self._recheck_silence(now)

    def _recheck_silence(self, now):
        """Silencio ja declarado: reconfirma com 0100 periodicamente. A central pode voltar a responder ao 0100 antes
        do 010C: encerra o silencio como "ECU ativa, RPM indisponivel" (nao motor funcionando); o evento historico
        da tentativa continua registrado."""
        kind, p = self._probe()
        if kind in (obd.ALIVE, obd.NEGATIVE):
            if kind == obd.ALIVE:
                change = self.elm.update_signature(p)
                if change:
                    self.session.event("ECU_IDENTIFIED", f"identificação da ECU {change}")
            self._end_silence(now, f"respondeu ao 0100 ({p.status}) com o 010C ainda sem resposta")
            self.rpm_unavailable_logged = True
            self.session.event("RPM_UNAVAILABLE", "ECU respondeu ao 0100 depois do silêncio, 010C ainda sem resposta: "
                                                  "ECU ativa, RPM indisponível (não é motor funcionando)")
        elif kind == obd.INVALID:
            self._check_protocol(now)

    def _confirm_identity(self, now):
        """Gravacao iniciada antes de a central se identificar: com a RPM respondendo e fora de tentativa, confirma a
        identidade pelo 0100. Igual a da preparacao: libera os DIDs. Outra: DIDs continuam fora e, se houver perfil
        preparado para ela, fecha para a proxima sessao usa-lo."""
        self._last_identity_check = now
        kind, p = self._probe()
        if kind != obd.ALIVE:
            return
        self.elm.update_signature(p)
        sig = self.elm.ecu_signature
        if not sig:
            return
        self.identity_pending = False
        if self.caps.ecu and sig == self.caps.ecu:
            self.session.put_meta({"ecu": sig, "identificacao_ecu": "confirmada durante a gravação"})
            self.session.event("ECU_CONFIRMED", f"identificação {sig} igual à da preparação" +
                               (": DIDs da preparação liberados" if self.dids_pending else ""))
            self.dids_pending = False
            return
        self.session.put_meta({"ecu": sig})
        try:
            better = bool(self.better_profile and self.better_profile(self.elm))
        except Exception:
            better = False
        tail = (": há perfil preparado para esta central, a gravação continua num novo segmento com ele" if better
                else ": DIDs da preparação continuam fora desta gravação" if self.dids_pending else "")
        self.session.event("ECU_IDENTIFIED", f"identificação {sig}" +
                           (f" diferente da preparação ({self.caps.ecu})" if self.caps.ecu else "") + tail)
        if better:
            self.restart_for_profile = True

    def _check_protocol(self, now):
        """Com o protocolo desconhecido (adaptador iniciado com a ignicao desligada), resposta ilegivel pode ser a
        central acordando num formato que o programa ainda nao espera: rele o ATDPN (no maximo 1 vez por segundo)."""
        if self.elm.protocol_detected:
            return
        if self._last_protocol_check is not None and now - self._last_protocol_check < 1000:
            return
        self._last_protocol_check = now
        try:
            change = self.elm.refresh_protocol()
        except OSError as e:
            raise _TransportLost(str(e))
        if change:
            self.rpm_unavailable_logged = False
            self.session.event("PROTOCOL_DETECTED", f"protocolo {change} (ATDPN) depois de a central acordar; "
                               "leituras anteriores no formato antigo")
            self.session.put_meta({"protocol": self.elm.protocol})
            if self.better_profile is not None:
                self.identity_pending = True

    def _end_silence(self, now, why):
        self.silent = False
        self.no_answer = 0
        self.last_silence_end = now
        s = self.silences[-1]
        self.silences[-1] = replace(s, end_ms=now)
        self.session.event("ECU_RESPONDING", f"{why} após {now - s.start_ms} ms")

    def _lost_during_attempt(self, a, status):
        """Reenvia o cabecalho e confirma com 0100 e ATRV; so associa a perda a tentativa depois dessa prova."""
        if self.elm.is_can11 and self.caps.dids:
            header = "cabeçalho reenviado OK" if obd.select_renault(self.elm) else "adaptador não confirmou o cabeçalho"
        else:
            header = "cabeçalho não alterado"
        kind, p = self._probe()
        alive, atrv = self._adapter_alive()
        self.session.event("ECU_PROBE", f"0100 {p.status} [{p.raw}]; {atrv}; protocolo {self.elm.protocol}; {header}")
        if kind in (obd.ALIVE, obd.NEGATIVE):
            self._end_silence(self.session.elapsed_ms(), "respondeu ao 0100 de confirmação")
        elif kind == obd.NO_ANSWER and alive and self.session.attempt_id != a:
            # a marcacao mudou durante a confirmacao: nao da para dizer em qual janela a perda aconteceu
            self.session.event("ECU_LOSS_AT_BOUNDARY", f"010C e 0100 sem resposta, mas a tentativa {a} mudou durante a "
                                                       "confirmação: perda não atribuída à tentativa")
        elif kind == obd.NO_ANSWER and alive:
            self.lost_confirmed.add(a)
            s = self.silences[-1]
            self.silences[-1] = replace(s, attempts=s.attempts | {a})
            self.session.event("ECU_LOST_DURING_ATTEMPT", f"confirmado: 010C ({status}) e 0100 sem resposta com a "
                               f"tentativa marcada e o adaptador ativo ({atrv})")
        else:
            self.session.event("ADAPTER_UNRESPONSIVE", f"confirmação inconclusiva (0100 {p.status}, {atrv}): perda da ECU não confirmada")

    def _track_spin(self):
        """Acompanha o giro; quando termina, registra o resultado e, se nao pegou, poe a leitura de falhas na frente."""
        s = self.spin_watch.update(self.session.elapsed_ms(), self.session.attempt_id, self.silent)
        if s is not None:
            self._spin_ended(s)

    def _spin_ended(self, s):
        ref = None
        try:
            ref = self.good_start.get(self.elm.ecu_signature) if self.good_start else None
        except (OSError, ValueError):
            pass
        text = spin.lines(s, ref)
        self.spin_lines += text
        self.last_spin = text
        self.session.event("SPIN_RESULT", " ".join(t.strip() for t in text))
        if s.end == spin.STARTED and self.good_start:
            try:
                self.good_start.save(self.elm.ecu_signature, iso(self.session.wall_ms()), s)
            except OSError:
                pass
        elif s.end in (spin.NOT_STARTED, spin.LOST):
            self.session.protect(f"giro {s.id} {spin.END_TEXT[s.end]}")
            self._failed_spin = (s, text)
            if s.end == spin.NOT_STARTED and self.dtc_snapshots and not any(j.urgent for j in self.dtc_jobs):
                modes = [m for m in FAILED_SPIN_MODES if self.elm.is_can11 or m not in obd.FAULT_MODULES]
                self.dtc_jobs.insert(0, _DtcJob(f"falha_{s.id}", modes, urgent=True))
        self.on_spin(s, text)

    def _spin_faults(self, job):
        """Junta os codigos lidos logo depois do giro ao texto dele. Sem resposta nao e "nenhuma falha"."""
        if self._failed_spin is None:
            return
        s, text = self._failed_spin
        self._failed_spin = None

        def part(name, match):
            r = [x for x in job.reads if x.status == QueryStatus.OK and match(x.mode)]
            codes = list(dict.fromkeys(c for x in r for c in x.codes))
            return f"{name}: " + ((", ".join(codes) or "nenhuma") if r else "sem resposta")
        extra = ("  Falhas lidas logo depois do giro: " +
                 part("injeção", lambda m: m in ("03", "07") or m.startswith("INJ")) + "; " +
                 part("imobilizador/UCH", lambda m: m.startswith("UCH")) + ".")
        at = len(self.spin_lines) - self.spin_lines[::-1].index(text[-1])
        self.spin_lines.insert(at, extra)
        self.last_spin = text + [extra]
        self.on_spin(s, self.last_spin)

    def _choose_profile(self, now):
        # giro em andamento, ou marcado e o motor ainda nao firmou: so o essencial, o mais rapido possivel
        stable = self.stable_since is not None and now - self.stable_since >= 5000
        self.focus = self.spin_watch.active or (self.session.attempt_id is not None and not stable)
        chs = self._choose_base(now)
        return self.focus_channels if self.focus else chs

    def _choose_base(self, now):
        if not self.full and not self.complete:
            return self.lean
        stable = self.stable_since is not None and now - self.stable_since >= 5000
        want = (self.session.attempt_id is None and not self.silent and stable
                and (self.last_silence_end is None or now - self.last_silence_end > 10_000))
        if self.complete:
            want = self.session.attempt_id is None and not self.silent and not self.spin_watch.active
        if want != self.use_full:
            self.use_full = want
            self.session.event("PROFILE_SWITCH", f"perfil completo ({'fora do giro' if self.complete else 'motor funcionando estável'})" if want
                               else "perfil de partida (sinais críticos)")
        return self.full_channels if self.use_full else self.lean

    def _queue_dtc(self, label):
        if self.dtc_snapshots:
            self.dtc_jobs.append(_DtcJob(label))

    def _dtc_step(self):
        """Uma consulta de falhas por ciclo, so com a ECU respondendo e fora de tentativa."""
        if self.dtc_jobs and self.dtc_jobs[0].urgent:
            if self.silent or self.spin_watch.active:
                return False
            self._dtc_query(self.dtc_jobs[0])
            return True
        # so com o motor funcionando estavel: com a chave ligada e o motor parado, uma consulta de falhas poderia
        # ocupar o adaptador bem no comeco do giro
        now = self.session.elapsed_ms()
        stable = self.stable_since is not None and now - self.stable_since >= 5000
        if (not self.dtc_jobs or self.silent or self.session.attempt_id is not None
                or self.ok_streak < self.timing.dtc_after_ok_cycles or not stable):
            return False
        self._dtc_query(self.dtc_jobs[0])
        return True

    def _dtc_query(self, job):
        mode = job.modes.pop(0)
        try:
            if mode in obd.FAULT_MODULES:
                reads = obd.module_dtc_read(self.elm, mode, min(self.timing.dtc_timeout_ms, 600))
                # volta ja para a injecao: o usuario pode girar de novo
                if self.caps.dids:
                    obd.select_renault(self.elm)
                else:
                    obd.reset_headers(self.elm)
            else:
                reads = obd.dtc_read(self.elm, mode, self.timing.dtc_timeout_ms)
        except (TransportError, OSError) as e:
            raise _TransportLost(str(e))
        self.session.dtc_rows(job.label, reads)
        job.reads += reads
        if not job.modes:
            self.dtc_jobs.remove(job)
            self.session.event("DTC_SNAPSHOT", self.session.dtc_summary(job.label, job.reads))
            if job.urgent:
                self._spin_faults(job)

    def _measure_speed(self):
        """Mede a leitura rapida uma vez por conexao, so com o motor estavel e fora de tentativa (nunca num giro)."""
        now = self.session.elapsed_ms()
        stable = self.stable_since is not None and now - self.stable_since >= 5000
        if self.elm.speed.measured or not self.elm.is_can11 or self.silent or self.session.attempt_id is not None or not stable:
            return
        try:
            fast_read.measure(self.elm, self.timing.did_timeout_ms)
        except (TransportError, OSError) as e:
            raise _TransportLost(str(e))
        self.session.event("READ_SPEED", self.elm.speed.note)

    def table(self):
        """Tabela para a tela, na ordem das colunas: ultimo valor de cada sinal e a idade, se tiver mais de 5 s."""
        now = self.session.elapsed_ms()
        out = []
        for c in self.session.columns:
            cell, ms = self.latest.get(c.id, (None, now))
            v = "..." if cell is None else (f"{fmt(cell.value)} {c.unit}" if cell.status == QueryStatus.OK else str(cell.status))
            out.append(f"{c.label:<50} {v}" + (f"  (há {(now - ms) // 1000} s)" if now - ms > 5000 else ""))
        return "\n".join(out)

    def _cycle(self, is_running, on_cycle):
        wall = self.session.wall_ms()
        ms = self.session.elapsed_ms()
        cells, line = {}, []
        boundary = False
        row_attempt = self.session.attempt_id
        try:
            r, a, b = self._timed(lambda: obd.query_pid(self.elm, 0x0C, timeout_ms=self.timing.pid_timeout_ms, expected_rx=self.rx))
            row_attempt, boundary = a, b
            v = self._num(r.reading)
            self._put(cells, "rpm", "rpm", r.query, r.reading[1] if r.reading else None, a, b)
            now = self.session.elapsed_ms()
            self.rpm_total += 1
            if r.status == QueryStatus.OK and v is not None:
                self.rpm_ok += 1
                self.ok_streak += 1
                if self.last_ok_rpm_ms is not None:
                    self.max_gap = max(self.max_gap or 0, now - self.last_ok_rpm_ms)
                self.last_ok_rpm_ms = now
            else:
                self.ok_streak = 0
            self.spin_watch.rpm(now, v)
            if a is not None or b:
                self.rpm.append(RpmPoint(now, a, r.status, v, b))
            self._cover(a, "010C", r.status == QueryStatus.OK and not b)
            self.stable_since = (self.stable_since if self.stable_since is not None else now) \
                if r.status == QueryStatus.OK and v is not None and v >= 500 else None
            line.append(f"rpm {fmt(v) if v is not None else r.status}")
            self._watch_ecu(r.status, a, b)
            self._track_spin()
            if (self.identity_pending and not self.silent and r.status == QueryStatus.OK and self.session.attempt_id is None
                    and (self._last_identity_check is None or now - self._last_identity_check >= 2000)):
                self._confirm_identity(now)
            cur = self.session.attempt_id
            if self.last_attempt_seen is not None and cur != self.last_attempt_seen:
                self._queue_dtc(f"apos_{self.last_attempt_seen}")
            self.last_attempt_seen = cur
            if self.silent:
                ch = next((c for c in self.lean if c.is_adapter_voltage), None)
                if ch:
                    boundary = self._read_channel(ch, cells, line) or boundary
                line.append("  (ECU sem resposta)")
            elif is_running() and not self._dtc_step():
                self._measure_speed()
                chs = self._choose_profile(self.session.elapsed_ms())
                for i in range(READS_PER_ROW if self.use_full else 1):
                    # marcaram um giro (ou Ctrl+C) no meio da linha: volta ja para a RPM e os sinais da partida
                    if i > 0 and (not is_running() or self.session.attempt_id != cur
                                  or (self.use_full and self.spin_watch.active)):
                        break
                    got = None
                    if self.use_full and i % 2 == 1:
                        # metade dos pedidos vai para sinais ainda nao lidos, para a tabela encher logo no comeco
                        got = self._read_next(chs, cells, line, lambda c: self.state[c.key].reads == 0)
                    if got is None:
                        got = self._read_next(chs, cells, line)
                    if got is None:
                        break
                    boundary = got or boundary
                    self._track_spin()
        finally:
            at = self.session.elapsed_ms()
            self.latest.update((cid, (c, at)) for cid, c in cells.items())
            self.session.row(cells, wall, ms, "FRONTEIRA_TENTATIVA" if boundary else "OK", row_attempt)
            att = f" [{self.session.attempt_id}]" if self.session.attempt_id else ""
            on_cycle(iso(wall)[11:23] + att + "  " + "".join(line))
        if self.silent:
            since = self.silences[-1].start_ms if self.silences else self.session.elapsed_ms()
            slow = self.timing.silent_poll_slow_ms
            fast = self.timing.silent_poll_ms
            self._pause(slow if slow is not None and self.session.elapsed_ms() - since > self.timing.silent_slow_after_ms else fast, is_running)

    def _pause(self, ms, is_running):
        left = ms
        while left > 0 and is_running():
            step = min(left, 200)
            self.sleep(step)
            left -= step

    def _try_reconnect(self, is_running):
        if self.reconnect is None:
            return False
        n = len(self.timing.reconnect_delays_ms)
        for i, delay in enumerate(self.timing.reconnect_delays_ms):
            self._pause(delay, is_running)
            if not is_running():
                return False
            self.session.event("RECONNECT_ATTEMPT", f"{i + 1} de {n}")
            try:
                e = self.reconnect()
            except Exception:
                e = None
            if e is None:
                continue
            if not is_running():
                return False
            if not e.speed.measured:
                e.speed = self.elm.speed  # mesmo adaptador: aproveita a medicao da conexao anterior
            self.elm = e
            self.did_length.clear()
            self.reconnects += 1
            self.no_answer = self.timeouts = 0
            if e.is_can11 and self.caps.dids:
                obd.select_renault(e)
            try:
                p = e.request("0100", self.timing.pid_timeout_ms, self.rx)
            except Exception:
                p = None
            ecu_change = e.update_signature(p) if p is not None and p.ok else None
            if (self.caps.ecu and e.ecu_signature and e.ecu_signature != self.caps.ecu and self.caps.dids
                    and not self.dids_suspended):
                self.dids_suspended = True
                self.session.event("ECU_CHANGED", f"identificação {e.ecu_signature} diferente da preparação ({self.caps.ecu}): "
                                   "DIDs da preparação suspensos nesta gravação; RPM e tensão continuam")
            elif ecu_change:
                self.session.event("ECU_IDENTIFIED", f"identificação da ECU {ecu_change}")
            ecu = "respondeu ao 0100" if p is not None and p.ok else f"sem resposta ao 0100 ({p.status if p else None})"
            issues = f"; inicialização: {', '.join(e.init_issues)}" if e.init_issues else ""
            self.session.event("RECONNECTED", f"adaptador pronto; protocolo {e.protocol}; ECU {ecu}{issues}")
            if self.caps.protocol and e.protocol != self.caps.protocol:
                self.session.event("PROTOCOL_CHANGED", f"protocolo {self.caps.protocol} -> {e.protocol}: sinais da preparação podem não valer")
            return True
        return False

    def _final_dtc(self):
        while self.dtc_jobs:
            j = self.dtc_jobs[0]
            if j.urgent:
                while j.modes:
                    self._dtc_query(j)
                continue
            if j.label == "inicio" and not j.reads:
                self.dtc_jobs.pop(0)
                self.session.event("DTC_SNAPSHOT", "inicio: não lida (ECU sem resposta estável); vale a foto do fim")
                continue
            while j.modes:
                reads = obd.dtc_read(self.elm, j.modes.pop(0), self.timing.dtc_timeout_ms)
                self.session.dtc_rows(j.label, reads)
                j.reads += reads
            self.dtc_jobs.pop(0)
            self.session.event("DTC_SNAPSHOT", self.session.dtc_summary(j.label, j.reads))
        reads = []
        for m in obd.DTC_MODES:
            reads += obd.dtc_read(self.elm, m, self.timing.dtc_timeout_ms)
        self.session.dtc("fim", reads)

    def run(self, is_running, on_cycle=lambda s: None):
        """Grava ate is_running() ficar falso, a ECU sumir por mais que close_after_silence_ms, o segmento passar
        de max_segment_ms ou a reconexao falhar. Sempre fecha a sessao. A primeira leitura e sempre a RPM."""
        cycles = 0
        end_reason = "parado pelo usuário"
        complete = True
        transport_ok = True
        segmented = False
        try:
            if self.elm.speed.measured:
                self.session.event("READ_SPEED", self.elm.speed.note)
            self._queue_dtc("inicio")
            while is_running():
                limit = self.timing.close_after_silence_ms
                since = self.silences[-1].start_ms if self.silent and self.silences else None
                if limit is not None and since is not None and self.session.elapsed_ms() - since > limit:
                    end_reason = f"ECU sem resposta por mais de {limit // 60000} min (provavelmente carro desligado)"
                    break
                if self.restart_for_profile and self.session.attempt_id is None and not self.silent:
                    end_reason = "central identificada: a gravação continua num novo segmento com o perfil preparado dela"
                    segmented = True
                    break
                seg = self.timing.max_segment_ms
                if seg is not None and self.session.elapsed_ms() > seg and self.session.attempt_id is None and not self.silent:
                    end_reason = f"segmento de {seg // 60000} min concluído (a gravação continua na próxima sessão)"
                    segmented = True
                    break
                try:
                    self._cycle(is_running, on_cycle)
                    cycles += 1
                except (_TransportLost, TransportError, OSError) as e:
                    cycles += 1
                    self.session.event("DISCONNECT", str(e))
                    if not self._try_reconnect(is_running):
                        transport_ok = False
                        if is_running():
                            end_reason = f"conexão perdida: {e}"
                            complete = False
                        break
            cut = self.spin_watch.interrupt(self.session.elapsed_ms())
            if cut is not None:
                self._spin_ended(cut)
            if self.dtc_snapshots and transport_ok and not self.silent:
                try:
                    self._final_dtc()
                except Exception as e:
                    self.session.event("DTC_SNAPSHOT", f"fim: falhou ({e})")
            for j in self.dtc_jobs:
                self.session.event("DTC_SNAPSHOT", f"{j.label}: não lida (ECU sem resposta ou gravação encerrada)")
        except KeyboardInterrupt:
            end_reason = "interrompido (Ctrl+C)"
        except Exception as e:
            end_reason = f"erro: {e or type(e).__name__}"
            complete = False
            self.session.event("ERROR", repr(e))
        finally:
            if self.lost_confirmed:
                self.session.protect("perda da ECU confirmada em " + ", ".join(sorted(self.lost_confirmed)))
            self.session.close(end_reason, complete)
        report = CrankReport(cycles, self.session.elapsed_ms(), end_reason, complete, self.rpm, self.volts, self.ecu_volts,
                             self.sync, self.loss, self.session.attempt_windows(), self.silences, self.reconnects,
                             {k: s.reads for k, s in self.state.items()}, self.rpm_total, self.rpm_ok, self.max_gap,
                             self.volts_min, self.ecu_volts_min, self.coverage, segmented, list(self.spin_lines))
        self.session.summary_provider = lambda: replace(report, attempts=self.session.attempt_windows()).summary()
        try:
            self.session.write_summary(report.summary())
        except Exception:
            pass
        return report


def _crank_dids():
    from .discovery import CRANK_DIDS
    return CRANK_DIDS


# ---------------------------------------------------------------------------
# Analise prudente
# ---------------------------------------------------------------------------
LOW_VOLTAGE = 9.6
MIN_RPM_RATE = 2.0
MAX_GAP_MS = 1000
MIN_VALID = 3


def _counts(pts):
    c = Counter(str(p.status) for p in pts if p.status != QueryStatus.OK)
    return ", ".join(f"{k} x{v}" for k, v in c.items())


def summarize(r):
    out = []
    secs = r.duration_ms / 1000.0
    rate = r.rpm_ok / secs if secs > 0 else 0.0
    gap = f", maior intervalo {r.rpm_max_gap_ms} ms" if r.rpm_max_gap_ms is not None else ""
    out.append(f"Resumo: {r.cycles} ciclos em {fmt(secs)} s, {r.rpm_ok} de {r.rpm_total} leituras de RPM válidas "
               f"({fmt(rate)} por segundo{gap}). Fim: {r.end_reason}.")
    if not r.complete:
        out.append("Gravação incompleta: os dados até a interrupção foram salvos.")
    if r.reconnects > 0:
        out.append(f"A conexão caiu e reconectou {r.reconnects} vez(es); veja eventos.csv.")
    if r.segmented:
        out.append("Gravação longa: continua na próxima sessão (mesma cadeia em sessao.properties).")
    if not r.attempts:
        out.append("Nenhuma tentativa de partida foi marcada (tecla Enter). "
                   + ("Os giros abaixo foram reconhecidos sozinhos, pelo sincronismo." if r.spins else
                      "Sem essa marcação o programa não tira conclusão sobre rotação; os dados ficam só como registro."))
    for a in r.attempts:
        out += _attempt(a, r)
    if r.spins:
        out += ["Giros reconhecidos pela central:"] + r.spins
    outside = [s for s in r.silences if not s.attempts]
    if outside:
        total = sum(((s.end_ms if s.end_ms is not None else r.duration_ms) - s.start_ms) for s in outside) / 1000.0
        out.append(f"A ECU não respondeu (010C e 0100) {len(outside)} vez(es) fora das tentativas ({fmt(total)} s no total), "
                   "com o adaptador ativo. O programa não lê o estado da chave: com a chave desligada isso é esperado; "
                   "se a chave estava ligada, vale investigar alimentação e comunicação da ECU.")
    if r.volts_min:
        m = r.volts_min
        out.append(f"Tensão mínima do adaptador (ATRV, no conector OBD) em toda a gravação: {fmt(m.volts)} V. "
                   "É amostrada; o mínimo real pode ter sido menor.")
    if r.ecu_volts_min:
        m = r.ecu_volts_min
        out.append(f"Tensão mínima informada pela ECU (0142) em toda a gravação: {fmt(m.volts)} V (outro ponto físico que o ATRV).")
    for name, pts in r.sync_states.items():
        seen = list(dict.fromkeys(fmt(p.value) for p in pts))
        out.append(f"{name}: valores vistos {', '.join(seen)} "
                   "(significado dos estados não confirmado para esta ECU; comparar com uma partida boa).")
    if len(r.loss_counter) >= 2:
        vals = [p.value for p in r.loss_counter]
        if any(b < a for a, b in zip(vals, vals[1:])):
            out.append(f"O contador de perdas de sincronismo diminuiu ({' -> '.join(dict.fromkeys(fmt(v) for v in vals))}): "
                       "possível reinício da ECU ou estouro do contador. Não dá para concluir perda de sinal.")
        elif vals[-1] > vals[0]:
            out.append(f"O contador de perdas de sincronismo mudou de {fmt(vals[0])} para {fmt(vals[-1])}. "
                       "Pode indicar perda de sincronismo, mas o significado exato não foi confirmado para esta ECU; "
                       "confirme com osciloscópio no sensor de rotação (CKP) e de fase (CMP).")
    return out


def _outcome_text(o):
    return {Outcome.STARTED: "marcada como PEGOU", Outcome.NOT_STARTED: "marcada como NÃO PEGOU",
            Outcome.INCONCLUSIVE: "marcada como inconclusiva"}.get(o, "resultado não marcado")


def _attempt(a, r):
    aid = a.id
    out = []
    end = a.end_ms if a.end_ms is not None else r.duration_ms
    dur = max(end - a.start_ms, 1)
    out.append(f"Tentativa {aid} ({_outcome_text(a.outcome)}, {fmt(dur / 1000.0)} s):")
    if any(aid in s.attempts for s in r.silences):
        out.append("  ATENÇÃO: a ECU parou de responder (010C e 0100, confirmado) durante esta tentativa, com o adaptador ativo (o programa não lê o estado da chave). "
                   "Verificar alimentação da ECU, relé principal, fusíveis, massas e a rede de diagnóstico; o resultado da "
                   "confirmação com 0100 e do cabeçalho está em eventos.csv (ECU_PROBE). Não conclui defeito da ECU sozinho.")
    vs = [p for p in r.volts if p.attempt == aid]
    if vs:
        m = min(vs, key=lambda p: p.volts)
        extra = (f" — abaixo de {fmt(LOW_VOLTAGE)} V (referência genérica, não especificação da ECU): "
                 "vale medir a queda de tensão na bateria, cabos e massas durante a partida.") if m.volts < LOW_VOLTAGE else "."
        out.append(f"  Tensão mínima do adaptador (ATRV) nesta tentativa: {fmt(m.volts)} V{extra}")
    evs = [p for p in r.ecu_volts if p.attempt == aid]
    if evs:
        out.append(f"  Tensão mínima informada pela ECU (0142) nesta tentativa: {fmt(min(p.volts for p in evs))} V.")
    boundary = sum(1 for p in r.rpm if p.boundary and p.attempt == aid)
    pts = [p for p in r.rpm if p.attempt == aid and not p.boundary]
    if boundary:
        out.append(f"  {boundary} leitura(s) de RPM cruzaram o início/fim da marcação e ficaram fora das contas.")
    if not pts:
        out.append("  Nenhuma leitura de RPM durante a marcação: evidência insuficiente.")
        return out + _coverage_line(r, aid)
    ok = [p for p in pts if p.status == QueryStatus.OK and p.rpm is not None]
    if not ok:
        out.append(f"  RPM indisponível ({_counts(pts)}). Isso NÃO é RPM zero: a ECU não respondeu ou a resposta foi inválida. "
                   "Verificar primeiro a comunicação (adaptador, alimentação e massa da ECU) antes de suspeitar de sensores.")
        return out + _coverage_line(r, aid)
    times = [p.ms for p in ok]
    edge_start = times[0] - a.start_ms
    edge_end = end - times[-1]
    max_gap = max([edge_start, edge_end] + [y - x for x, y in zip(times, times[1:])])
    rate = len(ok) * 1000.0 / dur
    coverage = (f"{len(ok)} de {len(pts)} leituras válidas, {fmt(rate)} por segundo, maior lacuna {max_gap} ms "
                f"(início {edge_start} ms, fim {edge_end} ms)")
    mx = max(p.rpm for p in ok)
    enough = len(ok) >= MIN_VALID and max_gap <= MAX_GAP_MS and len(ok) * 2 >= len(pts)
    if not enough and mx == 0.0:
        out.append(f"  Evidência insuficiente: RPM válida 0 em parte da janela, mas com cobertura baixa ({coverage}). "
                   "Não dá para concluir que a ECU não percebeu rotação.")
    elif mx == 0.0:
        out.append(f"  RPM válida igual a 0 durante o giro marcado ({coverage}). "
                   "É um indício de que a ECU não percebeu rotação, não uma prova de defeito: confirmar com osciloscópio "
                   "no sensor de rotação (CKP), chicote e conector durante a falha antes de trocar peças.")
    elif a.outcome == Outcome.STARTED:
        out.append(f"  Rotação registrada (máximo {fmt(mx)} rpm; {coverage}). "
                   "Serve de referência de partida boa para comparar com uma que falhe.")
    else:
        out.append(f"  A ECU informou rotação (máximo {fmt(mx)} rpm; {coverage}). "
                   "Isso mostra que algum giro foi percebido, mas não comprova sinal de rotação íntegro em toda a janela "
                   "nem sincronismo correto. Comparar com uma partida boa gravada nas mesmas condições.")
    if rate < MIN_RPM_RATE or max_gap > MAX_GAP_MS:
        out.append(f"  Resolução baixa: menos de {fmt(MIN_RPM_RATE)} leituras de RPM por segundo "
                   f"ou lacuna acima de {MAX_GAP_MS} ms; uma partida curta pode ter passado entre leituras. "
                   "Use \"preparar\" com o carro funcionando para o programa pular sinais sem resposta.")
    bad = len(pts) - len(ok)
    if bad:
        out.append(f"  {bad} leitura(s) de RPM sem resposta válida: {_counts(pts)}")
    return out + _coverage_line(r, aid)


def _coverage_line(r, aid):
    m = r.attempt_coverage.get(aid)
    if not m:
        return []
    return ["  Leituras por sinal nesta tentativa (válidas/total): " + ", ".join(f"{k} {a}/{b}" for k, (a, b) in m.items())]
