"""Giros do motor de partida reconhecidos sozinhos, comparados com uma partida boa (mesma logica do Spin.kt)."""
import os
from dataclasses import dataclass, field

from .obd import fmt
from .session import read_props, write_props

STARTED, NOT_STARTED, LOST, INTERRUPTED = "STARTED", "NOT_STARTED", "LOST", "INTERRUPTED"
END_TEXT = {STARTED: "pegou", NOT_STARTED: "não pegou", LOST: "a central parou de responder durante o giro",
            INTERRUPTED: "a gravação parou no meio do giro"}
IDLE_RPM = 500
LOW_VOLTAGE = 9.6
# sinais acompanhados num giro; "a confirmar" = nome de bases de outros Renault/Dacia, nao validado nesta central
WATCHED = {"2016": "sincronismo do virabrequim", "2014": "sincronismo do comando", "281C": "sinal da bomba",
           "202D": "imobilizador (a confirmar)", "2804": "tempo de injeção (a confirmar)"}


@dataclass
class Spin:
    id: str
    start_ms: int
    end_ms: int
    end: str
    attempt: str = None          # tentativa marcada em que o giro aconteceu (None = nao marcado)
    rpm_min: float = None
    rpm_max: float = None
    min_volts: float = None
    min_ecu_volts: float = None
    seen: dict = field(default_factory=dict)   # DID -> valores distintos vistos no giro; so sinais lidos aparecem


def _min(a, b):
    return b if a is None else min(a, b)


class SpinWatch:
    """A rotacao sozinha nao serve: com o motor parado a central repete a ultima que leu. Um motor que acabou de ser
    desligado passa por baixo de 500 rpm ainda sincronizado: nao e giro."""

    def __init__(self):
        self._sync = self._rpm = self._running_since = self._last_running = self._no_sync_since = None
        self._stopping = False
        self._seq = 0
        self.active = False

    def rpm(self, ms, v):
        self._rpm = v
        running = v is not None and v >= IDLE_RPM and bool(self._sync)
        self._running_since = (self._running_since if self._running_since is not None else ms) if running else None
        # mais de 1 s: a rotacao velha de antes da partida pode aparecer numa leitura com o sincronismo novo
        if self._running_since is not None and ms - self._running_since >= 1000:
            self._last_running = ms
        # so com sincronismo: sem ele a rotacao e a ultima repetida
        if self.active and v and self._sync:
            self._rpm_min = _min(self._rpm_min, v)
            self._rpm_max = v if self._rpm_max is None else max(self._rpm_max, v)

    def volts(self, v):
        if self.active:
            self._min_volts = _min(self._min_volts, v)

    def ecu_volts(self, v):
        if self.active:
            self._min_ecu = _min(self._min_ecu, v)

    def did(self, ms, did, v):
        if did == "2016":
            self._sync = v
            if v == 0:
                self._no_sync_since = self._no_sync_since if self._no_sync_since is not None else ms
                self._stopping = False
            else:
                self._no_sync_since = None
        if did == "2005":
            self.ecu_volts(v)
        # o 0 lido depois de soltar a chave nao e do giro
        if self.active and did in WATCHED and self._no_sync_since is None:
            self._seen.setdefault(did, set()).add(state(did, v))

    def update(self, ms, attempt, silent):
        """Atualiza o estado; devolve o giro que acabou de terminar. silent = a central parou de responder."""
        if not self.active:
            if silent or not self._sync or self._rpm is None or self._rpm >= IDLE_RPM or self._stopping:
                return None
            if self._last_running is not None and ms - self._last_running < 3000:
                self._stopping = True
                return None
            self.active = True
            self._start, self._attempt = ms, attempt
            self._rpm_min = self._rpm_max = self._rpm or None
            self._min_volts = self._min_ecu = None
            self._seen = {"2016": {state("2016", self._sync)}}
            return None
        self._attempt = self._attempt or attempt
        if silent:
            return self._finish(ms, LOST)
        if self._running_since is not None and ms - self._running_since >= 2000:
            return self._finish(ms, STARTED)
        if self._no_sync_since is not None and ms - self._no_sync_since >= 500:
            return self._finish(self._no_sync_since, NOT_STARTED)
        return None

    def interrupt(self, ms):
        return self._finish(ms, INTERRUPTED) if self.active else None

    def _finish(self, ms, end):
        self.active = False
        if end == LOST:
            self._sync = self._rpm = self._running_since = None
        self._seq += 1
        return Spin(f"G{self._seq}", self._start, ms, end, self._attempt, self._rpm_min, self._rpm_max, self._min_volts,
                    self._min_ecu, {k: "/".join(sorted(v)) for k, v in self._seen.items()})


@dataclass
class Ref:
    date: str
    seen: dict
    min_volts: float = None
    min_ecu_volts: float = None


class GoodStart:
    """A ultima partida que pegou em cada central, para comparar com as que falham."""

    def __init__(self, path):
        self.path = path

    def _load(self):
        return read_props(self.path) if os.path.exists(self.path) else {}

    def save(self, ecu, date, s):
        k = f"ecu{ecu.replace(':', '_')}."
        p = {a: b for a, b in self._load().items() if not a.startswith(k)}
        p[k + "data"] = date
        p.update({f"{k}did.{d}": v for d, v in s.seen.items()})
        for name, v in (("rpm", s.rpm_min), ("atrv", s.min_volts), ("ecuv", s.min_ecu_volts)):
            if v is not None:
                p[k + name] = str(v)
        os.makedirs(os.path.dirname(os.path.abspath(self.path)), exist_ok=True)
        write_props(self.path, p)

    def get(self, ecu):
        p = self._load()
        k = f"ecu{ecu.replace(':', '_')}."
        if k + "data" not in p:
            return None

        def num(n):
            return float(p[k + n]) if k + n in p else None
        pre = k + "did."
        return Ref(p[k + "data"], {a[len(pre):]: b for a, b in p.items() if a.startswith(pre)}, num("atrv"), num("ecuv"))


def state(did, v):
    """Tempo de injecao varia o tempo todo: so interessa se ha ou nao. Os outros sao estados."""
    if did == "2804":
        return "zero" if v == 0 else "acima de zero"
    return fmt(v)


def _v(x):
    return str(fmt(float(x))).replace(".", ",")


def _on(s, did):
    return any(x != "0" for x in s.seen[did].split("/")) if did in s.seen else None


def headline(s):
    """Resumo curto de um giro."""
    rpm = f" ({_v(s.rpm_min)} a {_v(s.rpm_max)} rpm)" if s.rpm_min is not None and s.rpm_max is not None and s.end != STARTED else ""
    sync = "sincronizou só o virabrequim" if _on(s, "2014") is False else "sincronizou"
    pump = {None: "sinal da bomba não lido", True: "sinal da bomba ativo", False: "sinal da bomba ficou em 0"}[_on(s, "281C")]
    att = f" ({s.attempt})" if s.attempt else ""
    return f"Giro {s.id}{att}, {_v((s.end_ms - s.start_ms) / 1000)} s: girou{rpm}, {sync}, {pump}, {END_TEXT[s.end]}."


def lines(s, ref):
    """O que foi visto, o que mudou em relacao a uma partida boa e o proximo teste. Nunca um diagnostico."""
    out = [headline(s)]
    volts = [t for t in (f"{_v(s.min_volts)} V no conector OBD" if s.min_volts is not None else None,
                         f"{_v(s.min_ecu_volts)} V informados pela central" if s.min_ecu_volts is not None else None) if t]
    if volts:
        out.append(f"  Menor tensão lida no giro: {'; '.join(volts)}.")
    if s.end not in (NOT_STARTED, LOST):
        return out
    return out + [
        _compare(s, ref), f"  Próximo teste, com a falha presente: {_next_test(s, ref)}",
        "  Isto é o que a central mostrou, não um diagnóstico: o significado exato destes sinais não está confirmado para esta central."]


def _compare(s, ref):
    if ref is None:
        return "  Ainda não há partida boa gravada para comparar: a próxima que pegar vira a referência."
    diff, same = [], []
    for did, name in WATCHED.items():
        a, b = ref.seen.get(did), s.seen.get(did)
        if a is None or b is None:
            continue
        if a == b:
            same.append(name)
        else:
            diff.append(f"{name} era {a}, agora {b}")
    for name, good, now in (("tensão no conector", ref.min_volts, s.min_volts), ("tensão da central", ref.min_ecu_volts, s.min_ecu_volts)):
        if good is not None and now is not None and good - now >= 1:
            diff.append(f"{name} caiu a {_v(now)} V (na boa, {_v(good)} V)")
    return (f"  Comparado com a partida boa de {ref.date[:16].replace('T', ' ')}: " +
            ("; ".join(diff) or "nenhuma diferença nos sinais lidos") + (f". Igual: {', '.join(same)}" if same else "") + ".")


def _next_test(s, ref):
    if s.end == LOST:
        parts = ["medir alimentação e aterramento da central com o arranque girando (ela parou de responder)."]
    elif _on(s, "2014") is False:
        parts = ["conferir com osciloscópio os sinais de rotação e de fase, e o sincronismo mecânico."]
    else:
        parts = [{
            False: "medir a tensão na bomba e no relé, e a alimentação e o aterramento da central, com o arranque girando; "
                   "ver se há centelha e pulso nos injetores.",
            True: "medir a pressão de combustível; ver se há centelha e pulso nos injetores.",
            None: "ver se há centelha, pulso nos injetores e tensão na bomba com o arranque girando."}[_on(s, "281C")]]
    if ref is not None and "202D" in ref.seen and "202D" in s.seen and ref.seen["202D"] != s.seen["202D"]:
        parts.append("O sinal do imobilizador está diferente da partida boa: ler também as falhas da UCH.")
    if s.min_ecu_volts is not None and s.min_ecu_volts < LOW_VOLTAGE:
        parts.append(f"A tensão da central ficou abaixo de {_v(LOW_VOLTAGE)} V: comparar com a medida direto na bateria.")
    return " ".join(parts)
