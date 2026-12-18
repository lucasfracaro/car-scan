"""Modo Partida / vigia (mesma logica do CrankCapture.kt). Somente leitura."""
import time
from collections import Counter
from dataclasses import dataclass, field, replace

from . import obd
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
OTHER_PID_MS = 2000
OTHER_DID_MS = 3000


def period(key, default=2000):
    return PERIODS.get(key, default)


def profile_pids(caps, full):
    base = [p for p in (0x42, 0x05, 0x0F) if p in caps.pids or (not caps.pids and p != 0x42)]
    if not full:
        return base
    return base + sorted(p for p in caps.pids if p != 0x0C and p not in base and (p in obd.PIDS or p == 0x03))


def channels(caps, full=False):
    out = [Channel("ATRV", period("ATRV"))]
    for pid in profile_pids(caps, full):
        k = f"01{pid:02X}"
        out.append(Channel(k, period(k, OTHER_PID_MS), pid=pid))
    for did in caps.dids:
        out.append(Channel(did, period(did, OTHER_DID_MS), did=did))
    return sorted(out, key=lambda c: c.period_ms)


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
    rpm: list
    volts: list
    ecu_volts: list
    sync_states: dict
    loss_counter: list
    attempts: list
    silences: list
    reconnects: int
    channel_reads: dict

    def summary(self):
        return summarize(self)


@dataclass
class CrankTiming:
    pid_timeout_ms: int = 1000
    did_timeout_ms: int = 1000
    silent_after: int = 3
    silent_poll_ms: int = 500
    reconnect_delays_ms: tuple = (1000, 3000, 10000)
    max_backoff_ms: int = 30000
    close_after_silence_ms: int = None


class _TransportLost(Exception):
    pass


class _ChannelState:
    def __init__(self):
        self.last_ms = None
        self.fails = 0
        self.reads = 0


class CrankCapture:
    """Le RPM em todo ciclo e os demais sinais intercalados por prioridade, gravando tudo em disco.
    Tolera a ECU sumir (chave desligada) e a porta cair (reconexao limitada)."""

    def __init__(self, elm, session, caps, timing=None, reconnect=None, sleep=None, full=False, dtc_snapshots=False):
        self.elm = elm
        self.session = session
        self.caps = caps
        self.timing = timing or CrankTiming()
        self.reconnect = reconnect
        self.sleep = sleep or (lambda ms: time.sleep(ms / 1000))
        self.dtc_snapshots = dtc_snapshots
        self.channels = channels(caps, full)
        self.rpm, self.volts, self.ecu_volts, self.loss, self.silences = [], [], [], [], []
        self.sync = {}
        self.reconnects = 0
        self.no_answer = 0
        self.silent = False
        self.rpm_unavailable_logged = False
        self.flagged = set()
        self.last_loss = None
        self.state = {c.key: _ChannelState() for c in self.channels}

    @property
    def rx(self):
        return obd.RENAULT_RX if self.elm.is_can11 else None

    def _effective_period(self, ch):
        s = self.state[ch.key]
        if s.fails < 3:
            return ch.period_ms
        factor = 1 << min(s.fails - 2, 8)
        return min(ch.period_ms * factor, max(self.timing.max_backoff_ms, ch.period_ms))

    def _pick_due(self, now):
        best, best_score = None, 1.0
        for ch in self.channels:
            last = self.state[ch.key].last_ms
            if last is None:
                return ch
            score = (now - last) / self._effective_period(ch)
            if score >= best_score:
                best, best_score = ch, score
        return best

    def _timed(self, read):
        before = self.session.attempt_id
        r = read()
        after = self.session.attempt_id
        return r, (before if before == after else (before or after)), before != after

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

    def _read_channel(self, ch, cells, line):
        st = self.state[ch.key]
        st.last_ms = self.session.elapsed_ms()
        st.reads += 1
        if ch.is_adapter_voltage:
            (q, v), a, b = self._timed(self.elm.adapter_voltage)
            status = q.status
            if v is not None and not b:
                self.volts.append(VoltPoint(self.session.elapsed_ms(), a, v))
            line.append(f"  bat {fmt(v) if v is not None else q.status}")
            self._put(cells, ADAPTER_COLUMN.id, "V", q, v, a, b)
        elif ch.pid is not None:
            col = pid_column(ch.pid)
            r, a, b = self._timed(lambda: obd.query_pid(self.elm, ch.pid, timeout_ms=self.timing.pid_timeout_ms, expected_rx=self.rx))
            status = r.status
            value = self._num(r.reading)
            if ch.pid == 0x42 and value is not None and not b:
                self.ecu_volts.append(VoltPoint(self.session.elapsed_ms(), a, value))
            line.append(f"  {col.id} {fmt(r.reading[1]) if r.reading else r.status}")
            self._put(cells, col.id, col.unit, r.query, r.reading[1] if r.reading else None, a, b)
        else:
            did = ch.did
            r, a, b = self._timed(lambda: obd.query_renault(self.elm, did, self.timing.did_timeout_ms))
            status = r.status
            for sig in RENAULT_BY_DID.get(did, []):
                s = r.status_of(sig)
                x = r.values.get(sig)
                self.session.sample(sig_id(sig), sig.unit, s, x, r.query, a, "FRONTEIRA_TENTATIVA" if b else "OK")
                cells[sig_id(sig)] = Cell(x, s)
                line.append(f"\n   {sig.name}: {fmt(x) if x is not None else s} {sig.unit if x is not None else ''}")
                if x is None:
                    continue
                p = SigPoint(self.session.elapsed_ms(), a, x)
                if did in ("2016", "2014"):
                    self.sync.setdefault(sig.name, []).append(p)
                if did == "2162":
                    prev = self.last_loss
                    if prev is not None and x != prev:
                        self.session.event("SYNC_COUNTER_CHANGE", f"{fmt(prev)} -> {fmt(x)}" +
                                           (" (diminuiu: possível reinício da ECU ou estouro)" if x < prev else ""))
                    self.last_loss = x
                    self.loss.append(p)
            if r.status == QueryStatus.TRANSPORT_ERROR:
                raise _TransportLost(r.query.error or "porta")
        st.fails = 0 if status == QueryStatus.OK else st.fails + 1

    def _probe(self):
        q = self.elm.request("0100", self.timing.pid_timeout_ms, self.rx)
        if q.status == QueryStatus.TRANSPORT_ERROR:
            raise _TransportLost(q.error or "porta")
        return q

    def _watch_ecu(self, status):
        """Qualquer resposta da central prova que ela esta viva; so NO DATA, timeout e erro de barramento contam
        como 'sem resposta'. Antes de declarar silencio, confirma com 0100."""
        now = self.session.elapsed_ms()
        if status in (QueryStatus.OK, QueryStatus.NEGATIVE_RESPONSE, QueryStatus.UNEXPECTED_RESPONSE, QueryStatus.PARSE_ERROR):
            self.no_answer = 0
            if self.silent:
                self._end_silence(now, "voltou a responder ao 010C")
            if status != QueryStatus.OK and not self.rpm_unavailable_logged:
                self.rpm_unavailable_logged = True
                self.session.event("RPM_UNAVAILABLE", f"ECU respondeu ao 010C, mas sem RPM válida ({status})")
            if status == QueryStatus.OK:
                self.rpm_unavailable_logged = False
            return
        if status in (QueryStatus.NO_DATA, QueryStatus.TIMEOUT, QueryStatus.BUS_ERROR):
            self.no_answer += 1
        else:
            return
        if not self.silent and self.no_answer >= self.timing.silent_after:
            p = self._probe()
            if p.ok:
                self.no_answer = 0
                if not self.rpm_unavailable_logged:
                    self.rpm_unavailable_logged = True
                    self.session.event("RPM_UNAVAILABLE", "010C sem resposta, mas a ECU respondeu ao 0100: ECU viva, RPM indisponível")
                return
            self.silent = True
            self.silences.append(Silence(now))
            if self.session.attempt_id is None:
                self.session.event("ECU_SILENT", f"010C e 0100 sem resposta ({p.status}); adaptador ativo. "
                                   "Pode ser chave desligada: o programa não lê o estado da chave.")
        a = self.session.attempt_id
        if self.silent and a is not None:
            s = self.silences[-1]
            self.silences[-1] = replace(s, attempts=s.attempts | {a})
            if a not in self.flagged:
                self.flagged.add(a)
                self._lost_during_attempt(status)

    def _end_silence(self, now, why):
        self.silent = False
        s = self.silences[-1]
        self.silences[-1] = replace(s, end_ms=now)
        self.session.event("ECU_RESPONDING", f"{why} após {now - s.start_ms} ms")

    def _lost_during_attempt(self, status):
        self.session.event("ECU_LOST_DURING_ATTEMPT", f"010C sem resposta ({status}) com a tentativa marcada (chave ligada)")
        if self.elm.is_can11 and self.caps.dids:
            header = "cabeçalho reenviado OK" if obd.select_renault(self.elm) else "adaptador não confirmou o cabeçalho"
        else:
            header = "cabeçalho não alterado"
        p = self._probe()
        self.session.event("ECU_PROBE", f"0100 {p.status} [{p.raw}]; protocolo {self.elm.protocol}; {header}")
        if p.ok:
            self._end_silence(self.session.elapsed_ms(), "respondeu ao 0100 de confirmação")

    def _cycle(self, is_running, on_cycle):
        wall = self.session.wall_ms()
        ms = self.session.elapsed_ms()
        cells, line = {}, []
        try:
            r, a, b = self._timed(lambda: obd.query_pid(self.elm, 0x0C, timeout_ms=self.timing.pid_timeout_ms, expected_rx=self.rx))
            v = self._num(r.reading)
            self._put(cells, "rpm", "rpm", r.query, r.reading[1] if r.reading else None, a, b)
            self.rpm.append(RpmPoint(self.session.elapsed_ms(), a, r.status, v, b))
            line.append(f"rpm {fmt(v) if v is not None else r.status}")
            self._watch_ecu(r.status)
            if self.silent:
                ch = next((c for c in self.channels if c.is_adapter_voltage), None)
                if ch:
                    self._read_channel(ch, cells, line)
                line.append("  (ECU sem resposta)")
            elif is_running():
                ch = self._pick_due(self.session.elapsed_ms())
                if ch:
                    self._read_channel(ch, cells, line)
        finally:
            self.session.row(cells, wall, ms)
            att = f" [{self.session.attempt_id}]" if self.session.attempt_id else ""
            on_cycle(iso(wall)[11:23] + att + "  " + "".join(line))
        if self.silent:
            self._pause(self.timing.silent_poll_ms, is_running)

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
            self.elm = e
            self.reconnects += 1
            self.no_answer = 0
            if e.is_can11 and self.caps.dids:
                obd.select_renault(e)
            try:
                p = e.request("0100", self.timing.pid_timeout_ms, self.rx)
            except Exception:
                p = None
            ecu = "respondeu ao 0100" if p is not None and p.ok else f"sem resposta ao 0100 ({p.status if p else None})"
            issues = f"; inicialização: {', '.join(e.init_issues)}" if e.init_issues else ""
            self.session.event("RECONNECTED", f"adaptador pronto; protocolo {e.protocol}; ECU {ecu}{issues}")
            return True
        return False

    def _snapshot(self, label):
        if not self.dtc_snapshots:
            return
        try:
            self.session.dtc(label, obd.dtc_snapshot(self.elm, self.timing.pid_timeout_ms))
        except Exception as e:
            self.session.event("DTC_SNAPSHOT", f"{label}: falhou ({e})")

    def run(self, is_running, on_cycle=lambda s: None):
        """Grava ate is_running() ficar falso, a ECU sumir por mais que close_after_silence_ms ou a reconexao
        falhar. Sempre fecha a sessao, inclusive em erro, preservando o que ja foi gravado."""
        cycles = 0
        end_reason = "parado pelo usuário"
        complete = True
        transport_ok = True
        try:
            self._snapshot("inicio")
            while is_running():
                limit = self.timing.close_after_silence_ms
                since = self.silences[-1].start_ms if self.silent and self.silences else None
                if limit is not None and since is not None and self.session.elapsed_ms() - since > limit:
                    end_reason = f"ECU sem resposta por mais de {limit // 60000} min (provavelmente carro desligado)"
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
            if transport_ok and not self.silent:
                self._snapshot("fim")
        except KeyboardInterrupt:
            end_reason = "interrompido (Ctrl+C)"
        except Exception as e:
            end_reason = f"erro: {e or type(e).__name__}"
            complete = False
            self.session.event("ERROR", repr(e))
        finally:
            self.session.close(end_reason, complete)
        report = CrankReport(cycles, self.session.elapsed_ms(), end_reason, complete, self.rpm, self.volts, self.ecu_volts,
                             self.sync, self.loss, self.session.attempt_windows(), self.silences, self.reconnects,
                             {k: s.reads for k, s in self.state.items()})
        try:
            self.session.write_summary(report.summary())
        except Exception:
            pass
        return report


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
    ok_rpm = [p for p in r.rpm if p.status == QueryStatus.OK and p.rpm is not None]
    secs = r.duration_ms / 1000.0
    rate = len(ok_rpm) / secs if secs > 0 else 0.0
    gaps = [b.ms - a.ms for a, b in zip(ok_rpm, ok_rpm[1:])]
    gap = f", maior intervalo {max(gaps)} ms" if gaps else ""
    out.append(f"Resumo: {r.cycles} ciclos em {fmt(secs)} s, {len(ok_rpm)} de {len(r.rpm)} leituras de RPM válidas "
               f"({fmt(rate)} por segundo{gap}). Fim: {r.end_reason}.")
    if not r.complete:
        out.append("Gravação incompleta: os dados até a interrupção foram salvos.")
    if r.reconnects > 0:
        out.append(f"A conexão caiu e reconectou {r.reconnects} vez(es); veja eventos.csv.")
    if not r.attempts:
        out.append("Nenhuma tentativa de partida foi marcada (tecla Enter). "
                   "Sem essa marcação o programa não tira conclusão sobre rotação; os dados ficam só como registro.")
    for a in r.attempts:
        out += _attempt(a, r)
    outside = [s for s in r.silences if not s.attempts]
    if outside:
        total = sum(((s.end_ms if s.end_ms is not None else r.duration_ms) - s.start_ms) for s in outside) / 1000.0
        out.append(f"A ECU não respondeu (010C e 0100) {len(outside)} vez(es) fora das tentativas ({fmt(total)} s no total), "
                   "com o adaptador ativo. O programa não lê o estado da chave: com a chave desligada isso é esperado; "
                   "se a chave estava ligada, vale investigar alimentação e comunicação da ECU.")
    if r.volts:
        m = min(r.volts, key=lambda p: p.volts)
        out.append(f"Tensão mínima do adaptador (ATRV, no conector OBD) em toda a gravação: {fmt(m.volts)} V. "
                   "É amostrada; o mínimo real pode ter sido menor.")
    if r.ecu_volts:
        m = min(r.ecu_volts, key=lambda p: p.volts)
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
        out.append("  ATENÇÃO: a ECU parou de responder (010C e 0100) durante esta tentativa, com o adaptador ativo e a chave ligada. "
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
        return out
    ok = [p for p in pts if p.status == QueryStatus.OK and p.rpm is not None]
    if not ok:
        out.append(f"  RPM indisponível ({_counts(pts)}). Isso NÃO é RPM zero: a ECU não respondeu ou a resposta foi inválida. "
                   "Verificar primeiro a comunicação (adaptador, alimentação e massa da ECU) antes de suspeitar de sensores.")
        return out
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
    return out
