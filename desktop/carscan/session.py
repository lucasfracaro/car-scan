"""Gravacao em disco (mesmo formato do Session.kt do Android).

Arquivos na pasta da sessao:
  dados.csv          tabela larga, uma linha por ciclo, colunas fixas (valor + status de cada sinal)
  amostras.csv       tabela longa, uma linha por leitura, com status, latencia e resposta bruta
  eventos.csv        inicio/fim, tentativas de partida, perda/retorno de comunicacao, erros
  falhas.csv         fotos das falhas (inicio/fim)
  resumo.txt         analise da sessao
  sessao.properties  metadados e status (RECORDING enquanto grava, COMPLETE ou INCOMPLETE)
CSV: separador virgula, decimal com ponto, aspas quando preciso (RFC 4180). Tudo vai para o disco a cada ciclo.
"""
import datetime as dt
import os
import threading
import time
from dataclasses import dataclass, replace

from .elm import QueryStatus
from .obd import fmt


class Clock:
    def wall_ms(self):
        return int(time.time() * 1000)

    def mono_ns(self):
        return time.monotonic_ns()


SYSTEM_CLOCK = Clock()


def esc(s):
    s = str(s)
    if any(c in s for c in ',"\n\r;'):
        return '"' + s.replace('"', '""') + '"'
    return s


def csv_line(cells):
    return ",".join(esc(c) for c in cells)


def number(v):
    """Ate 3 casas (preserva 0,001 V do 0142), sem zeros inuteis, sempre com ponto."""
    from decimal import ROUND_HALF_UP, Decimal
    if v != v or v in (float("inf"), float("-inf")):
        return ""
    d = Decimal(v).quantize(Decimal("0.001"), rounding=ROUND_HALF_UP).normalize()
    t = format(d, "f")
    return "0" if t in ("-0", "0", "-0.000") else t


def csv_value(v):
    if v is None:
        return ""
    if isinstance(v, bool):
        return str(v)
    if isinstance(v, int):
        return str(v)
    if isinstance(v, float):
        return number(v)
    return str(v)


def iso(ms):
    t = dt.datetime.fromtimestamp(ms / 1000).astimezone()
    return t.isoformat(timespec="milliseconds")


@dataclass(frozen=True)
class Column:
    id: str
    label: str
    unit: str = ""


@dataclass(frozen=True)
class AttemptWindow:
    id: str
    start_ms: int
    end_ms: int = None
    outcome: str = None


class Outcome:
    STARTED = "PEGOU"
    NOT_STARTED = "NAO_PEGOU"
    INCONCLUSIVE = "INCONCLUSIVA"


@dataclass(frozen=True)
class Cell:
    value: object
    status: QueryStatus


STATUS_RECORDING = "RECORDING"
STATUS_COMPLETE = "COMPLETE"
STATUS_INCOMPLETE = "INCOMPLETE"
FILES = ("dados.csv", "amostras.csv", "eventos.csv", "falhas.csv", "resumo.txt", "sessao.properties")


def _esc_prop(s):
    return str(s).replace("\\", "\\\\").replace("\n", "\\n").replace("=", "\\=").replace(":", "\\:")


def write_props(path, props):
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        f.write("#Car Scan\n")
        for k, v in props.items():
            f.write(f"{k}={_esc_prop(v)}\n")
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)   # troca atomica: nunca deixa o arquivo pela metade


def read_props(path):
    props = {}
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\n")
            if not line or line[0] in "#!":
                continue
            out, i, key = [], 0, None
            while i < len(line):
                c = line[i]
                if c == "\\" and i + 1 < len(line):
                    n = line[i + 1]
                    out.append({"n": "\n", "t": "\t"}.get(n, n))
                    i += 2
                    continue
                if key is None and c in "=:":
                    key = "".join(out)
                    out = []
                else:
                    out.append(c)
                i += 1
            if key is None:
                key, out = "".join(out), []
            props[key.strip()] = "".join(out)
    return props


class Session:
    def __init__(self, directory, sid, kind, columns, clock=SYSTEM_CLOCK, meta=None):
        ids = [c.id for c in columns]
        if len(set(ids)) != len(ids):
            raise ValueError("colunas repetidas")
        self.dir, self.id, self.kind, self.columns, self.clock = directory, sid, kind, list(columns), clock
        self._ids = set(ids)
        self.start_mono = clock.mono_ns()
        self._lock = threading.RLock()
        self.rows = 0
        self.closed = False
        self.attempt_id = None
        self._seq = 0
        self._windows = []
        self._explicit_protection = None
        self.props = dict(meta or {})
        self.summary_provider = None   # refaz o resumo quando o resultado chega depois do fim
        self.props.update(schema_version="2", session_id=sid, kind=kind, started=iso(clock.wall_ms()),
                          status=STATUS_RECORDING, columns="|".join(ids))
        self._save_props()
        self._wide = self._open("dados.csv")
        self._long = self._open("amostras.csv")
        self._events = self._open("eventos.csv")
        head = ["hora", "ms", "tentativa", "qualidade"]
        for c in columns:
            head += [f"{c.label} ({c.unit})" if c.unit else c.label, f"{c.id}_status"]
        self._wide.write(csv_line(head) + "\n")
        self._long.write(csv_line(["session_id", "tentativa", "hora", "ms", "ms_envio", "sinal", "pedido", "status",
                                   "valor", "unidade", "latencia_ms", "qualidade", "erro", "resposta_bruta"]) + "\n")
        self._events.write(csv_line(["hora", "ms", "evento", "tentativa", "detalhes"]) + "\n")
        self.flush()
        self.event("SESSION_START", kind)

    def _open(self, name):
        return open(os.path.join(self.dir, name), "a", encoding="utf-8", newline="")

    def wall_ms(self):
        return self.clock.wall_ms()

    def elapsed_ms(self):
        return (self.clock.mono_ns() - self.start_mono) // 1_000_000

    _UNSET = object()

    def sample(self, signal, unit, status, value, q=None, attempt=_UNSET, quality="OK", wall_ms=None, ms=None):
        """Uma leitura (tabela longa). attempt = tentativa no envio; FRONTEIRA_TENTATIVA se a marcacao mudou."""
        with self._lock:
            if self.closed:
                return
            if attempt is Session._UNSET:
                attempt = self.attempt_id
            ex = q.exchange if q is not None else None
            sent = str((ex.started_ns - self.start_mono) // 1_000_000) if ex else ""
            lat = q.latency_ms if q is not None else None
            self._long.write(csv_line([
                self.id, attempt or "", iso(self.clock.wall_ms() if wall_ms is None else wall_ms),
                self.elapsed_ms() if ms is None else ms, sent, signal,
                q.command if q is not None else "", str(status),
                csv_value(value) if status == QueryStatus.OK else "", unit,
                "" if lat is None else lat, quality, (q.error or "") if q is not None else "",
                q.raw if q is not None else ""]) + "\n")

    def dtc(self, label, reads, announce=True):
        """Foto das falhas (falhas.csv)."""
        with self._lock:
            if self.closed:
                return
            self.dtc_rows(label, reads)
            if announce:
                self.event("DTC_SNAPSHOT", self.dtc_summary(label, reads))

    def dtc_rows(self, label, reads):
        """So as linhas de falhas.csv (gravadas uma a uma)."""
        with self._lock:
            if self.closed:
                return
            path = os.path.join(self.dir, "falhas.csv")
            lines = []
            if not os.path.exists(path):
                lines.append(csv_line(["hora", "ms", "momento", "pedido", "modulo", "status", "codigos", "erro", "resposta_bruta"]))
            for r in reads:
                lines.append(csv_line([iso(self.clock.wall_ms()), self.elapsed_ms(), label, r.mode, r.ecu, str(r.status),
                                       " ".join(r.codes), r.error or "", r.raw]))
            with open(path, "a", encoding="utf-8", newline="") as f:
                f.write("\n".join(lines) + "\n")

    @staticmethod
    def dtc_summary(label, reads):
        ok = [f"{r.mode}@{r.ecu} {' '.join(r.codes) or 'nenhum'}" for r in reads if r.status == QueryStatus.OK]
        return f"{label}: " + ("; ".join(ok) or "sem resposta")

    def write_summary(self, lines):
        with open(os.path.join(self.dir, "resumo.txt"), "w", encoding="utf-8") as f:
            f.write("\n".join(lines) + "\n")

    def row(self, cells, wall_ms=None, ms=None, quality="OK", attempt=_UNSET):
        """Uma linha da tabela larga. Coluna sem celula vira NOT_SAMPLED; nunca desalinha."""
        with self._lock:
            if self.closed:
                return
            unknown = set(cells) - self._ids
            if unknown:
                raise ValueError(f"colunas desconhecidas: {sorted(unknown)}")
            if attempt is Session._UNSET:
                attempt = self.attempt_id
            out = [iso(self.clock.wall_ms() if wall_ms is None else wall_ms),
                   self.elapsed_ms() if ms is None else ms, attempt or "", quality]
            for c in self.columns:
                cell = cells.get(c.id) or Cell(None, QueryStatus.NOT_SAMPLED)
                out += [csv_value(cell.value) if cell.status == QueryStatus.OK else "", str(cell.status)]
            assert len(out) == 4 + 2 * len(self.columns)
            self._wide.write(csv_line(out) + "\n")
            self.rows += 1
            self.flush()

    def event(self, kind, details=""):
        with self._lock:
            if self.closed:
                return
            self._events.write(csv_line([iso(self.clock.wall_ms()), self.elapsed_ms(), kind, self.attempt_id or "", details]) + "\n")
            self.flush()

    def toggle_attempt(self):
        """Liga/desliga a janela de tentativa. Devolve o id aberto, ou None se fechou."""
        with self._lock:
            cur = self.attempt_id
            if cur is None:
                self._seq += 1
                aid = f"T{self._seq}"
                self.attempt_id = aid
                self._windows.append(AttemptWindow(aid, self.elapsed_ms()))
                self.event("ATTEMPT_STARTED", "marcado pelo usuário")
                return aid
            self.event("ATTEMPT_ENDED", "marcado pelo usuário")
            self._end_window(cur)
            self.attempt_id = None
            return None

    def _end_window(self, aid):
        for i in range(len(self._windows) - 1, -1, -1):
            if self._windows[i].id == aid:
                if self._windows[i].end_ms is None:
                    self._windows[i] = replace(self._windows[i], end_ms=self.elapsed_ms())
                return

    def set_outcome(self, attempt, outcome):
        """Resultado da tentativa. Depois do fim da gravacao, vai para eventos.csv e sessao.properties e o resumo
        e refeito."""
        with self._lock:
            for i in range(len(self._windows) - 1, -1, -1):
                if self._windows[i].id == attempt:
                    self._windows[i] = replace(self._windows[i], outcome=outcome)
                    break
            else:
                return False
            line = csv_line([iso(self.clock.wall_ms()), self.elapsed_ms(), "ATTEMPT_RESULT", attempt,
                             outcome + (" (informado depois do fim da gravação)" if self.closed else "")]) + "\n"
            if not self.closed:
                self._events.write(line)
                self.flush()
                return True
            with open(os.path.join(self.dir, "eventos.csv"), "a", encoding="utf-8", newline="") as f:
                f.write(line)
            # rele o arquivo: a exportacao (mark_exported) pode te-lo mudado depois do fechamento
            try:
                self.props.update(read_props(os.path.join(self.dir, "sessao.properties")))
            except Exception:
                pass
            self.props[f"resultado_{attempt}"] = outcome
            # a copia exportada nao tem este resultado: a limpeza volta a tratar a sessao como nao exportada
            exported = self.props.pop("exported", None)
            if exported is not None:
                self.props["exportada_antes_do_resultado"] = exported
            self.props.pop("protegida", None)
            reason = self._protection()
            if reason:
                self.props["protegida"] = reason
            self._save_props()
            if self.summary_provider:
                try:
                    self.write_summary(self.summary_provider())
                except Exception:
                    pass
            return True

    def note(self, type_, details, meta=None):
        """Evento (e metadados) que pode chegar depois do fechamento (ex.: resultado de uma marcacao feita antes da
        gravacao). Depois do fechamento, invalida a copia ja exportada. Devolve True se gravou."""
        meta = meta or {}
        with self._lock:
            if not self.closed:
                self.event(type_, details)
                if meta:
                    self.put_meta(meta)
                return True
            try:
                with open(os.path.join(self.dir, "eventos.csv"), "a", encoding="utf-8", newline="") as f:
                    f.write(csv_line([iso(self.clock.wall_ms()), self.elapsed_ms(), type_, "", details]) + "\n")
                ok = True
            except OSError:
                ok = False
            try:
                self.props.update(read_props(os.path.join(self.dir, "sessao.properties")))
            except Exception:
                pass
            self.props.update(meta)
            exported = self.props.pop("exported", None)
            if exported is not None:
                self.props["exportada_antes_do_resultado"] = exported
            try:
                self._save_props()
            except OSError:
                return False
            return ok

    def _protection(self):
        """Motivo para a limpeza nao apagar: tentativa que nao pegou, inconclusiva ou SEM RESULTADO informado (a pane
        real pode acontecer sem ninguem responder), gravacao incompleta ou protecao explicita. None se todas pegaram."""
        if self._explicit_protection:
            return self._explicit_protection
        for w in self._windows:
            if w.outcome in (Outcome.NOT_STARTED, Outcome.INCONCLUSIVE):
                return f"tentativa {w.id} {w.outcome}"
        for w in self._windows:
            if not w.outcome:
                return f"tentativa {w.id} sem resultado informado"
        if self.props.get("incompleta") == "true":
            return "gravação incompleta"
        return None

    def put_meta(self, m):
        with self._lock:
            self.props.update(m)
            self._save_props()

    def protect(self, reason):
        """Evidencia importante: a limpeza automatica nao apaga (ver retention)."""
        with self._lock:
            if not self._explicit_protection:
                self._explicit_protection = reason
            self.props.setdefault("protegida", reason)
            if self.closed:
                self._save_props()

    @property
    def last_attempt(self):
        with self._lock:
            return self._windows[-1] if self._windows else None

    def attempt_windows(self):
        with self._lock:
            return list(self._windows)

    def flush(self):
        for f in (self._wide, self._long, self._events):
            f.flush()

    def close(self, reason="encerrada", complete=True):
        with self._lock:
            if self.closed:
                return
            if self.attempt_id:
                self.event("ATTEMPT_ENDED", "fim da sessão")
                self._end_window(self.attempt_id)
                self.attempt_id = None
            self.event("SESSION_END", reason)
            for w in self._windows:
                if w.outcome:
                    self.props[f"resultado_{w.id}"] = w.outcome
            if not complete:
                self.props["incompleta"] = "true"
            if "protegida" not in self.props:
                why = self._protection()
                if why:
                    self.props["protegida"] = why
            self.closed = True
            for f in (self._wide, self._long, self._events):
                try:
                    f.close()
                except Exception:
                    pass
            self.props.update(status=STATUS_COMPLETE if complete else STATUS_INCOMPLETE,
                              ended=iso(self.clock.wall_ms()), end_reason=reason, rows=str(self.rows))
            self._save_props()

    def _save_props(self):
        write_props(os.path.join(self.dir, "sessao.properties"), self.props)


@dataclass(frozen=True)
class SessionInfo:
    dir: str
    id: str
    kind: str
    status: str
    end_reason: str
    exported: bool
    protected_reason: str = None


class SessionStore:
    """Uma pasta por sessao; nunca sobrescreve."""

    def __init__(self, root, clock=SYSTEM_CLOCK):
        self.root, self.clock = root, clock

    def start(self, kind, columns, meta=None):
        os.makedirs(self.root, exist_ok=True)
        base = dt.datetime.fromtimestamp(self.clock.wall_ms() / 1000).strftime("%Y%m%d_%H%M%S") + "_" + kind
        name, i = base, 2
        while os.path.exists(os.path.join(self.root, name)):
            name = f"{base}_{i}"
            i += 1
        d = os.path.join(self.root, name)
        os.makedirs(d)
        return Session(d, name, kind, columns, self.clock, meta)

    def list(self):
        if not os.path.isdir(self.root):
            return []
        out = []
        for name in sorted(os.listdir(self.root)):
            d = os.path.join(self.root, name)
            if os.path.isdir(d):
                info = self.info(d)
                if info:
                    out.append(info)
        return out

    def info(self, d):
        f = os.path.join(d, "sessao.properties")
        if not os.path.exists(f):
            return None
        p = read_props(f)
        return SessionInfo(d, p.get("session_id", os.path.basename(d)), p.get("kind", ""), p.get("status", ""),
                           p.get("end_reason"), "exported" in p, p.get("protegida"))

    def _update(self, d, change):
        f = os.path.join(d, "sessao.properties")
        p = read_props(f)
        change(p)
        write_props(f, p)

    def mark_exported(self, d):
        self._update(d, lambda p: p.__setitem__("exported", iso(self.clock.wall_ms())))

    def unexported_incomplete(self):
        return [s for s in self.list() if s.status == STATUS_INCOMPLETE and not s.exported]

    def recover_incomplete(self, exclude=()):
        """Sessoes que ficaram em RECORDING (programa fechado no meio) viram INCOMPLETE; dados mantidos."""
        excl = {os.path.abspath(e) for e in exclude}
        out = []
        reason = "programa fechado durante a gravação (recuperada)"
        for s in self.list():
            if s.status != STATUS_RECORDING or os.path.abspath(s.dir) in excl:
                continue

            def ch(p):
                p.update(status=STATUS_INCOMPLETE, end_reason=reason, recovered=iso(self.clock.wall_ms()))
                p.setdefault("protegida", "gravação interrompida")
            self._update(s.dir, ch)
            with open(os.path.join(s.dir, "eventos.csv"), "a", encoding="utf-8", newline="") as f:
                f.write(csv_line([iso(self.clock.wall_ms()), "", "SESSION_RECOVERED", "", "sessão interrompida; dados preservados"]) + "\n")
            out.append(replace(s, status=STATUS_INCOMPLETE, end_reason=reason))
        return out
