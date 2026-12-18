"""Limite de armazenamento (mesma logica do Retention.kt): apaga gravacoes mais velhas que max_days e,
se ainda passar de max_bytes, as mais antigas ate caber. Nunca apaga:
  - as pastas em keep ou ainda gravando (status RECORDING);
  - evidencia importante nao exportada: sessao 'protegida' (tentativa que nao pegou ou inconclusiva, perda da
    ECU confirmada, incompleta ou interrompida).
Se essas sessoes sozinhas passarem do limite, o resultado avisa (over_limit) em vez de apagar."""
import os
import shutil
import time
from dataclasses import dataclass, field

from .session import STATUS_INCOMPLETE, STATUS_RECORDING, read_props


@dataclass
class Result:
    deleted: list
    kept_bytes: int
    protected_kept: list = field(default_factory=list)
    over_limit: bool = False


def _files(d):
    for base, _, names in os.walk(d):
        for n in names:
            yield os.path.join(base, n)


def size(d):
    return sum(os.path.getsize(f) for f in _files(d))


def _last_modified(d):
    return max((os.path.getmtime(f) for f in _files(d)), default=os.path.getmtime(d))


def keep_reason(d):
    f = os.path.join(d, "sessao.properties")
    if not os.path.exists(f):
        return None
    try:
        p = read_props(f)
    except Exception:
        return None
    if p.get("status") == STATUS_RECORDING:
        return "gravando"
    if "exported" in p:
        return None
    if p.get("protegida"):
        return p["protegida"]
    if p.get("status") == STATUS_INCOMPLETE:
        return "incompleta, não exportada"
    return None


def prune(root, max_days, max_bytes, now_ms=None, keep=()):
    now = (now_ms if now_ms is not None else time.time() * 1000) / 1000
    keep_abs = {os.path.abspath(k) for k in keep}
    if not os.path.isdir(root):
        return Result([], 0)
    all_dirs = [os.path.join(root, n) for n in os.listdir(root) if os.path.isdir(os.path.join(root, n))]
    held = [d for d in all_dirs if os.path.abspath(d) in keep_abs or keep_reason(d)]
    dirs = sorted((d for d in all_dirs if d not in held), key=_last_modified)
    deleted, remaining = [], []
    for d in dirs:
        if now - _last_modified(d) > max_days * 86400:
            shutil.rmtree(d, ignore_errors=True)
            if not os.path.exists(d):
                deleted.append(os.path.basename(d))
        else:
            remaining.append(d)
    total = sum(size(d) for d in remaining) + sum(size(d) for d in held)
    for d in remaining:
        if total <= max_bytes:
            break
        s = size(d)
        shutil.rmtree(d, ignore_errors=True)
        if not os.path.exists(d):
            deleted.append(os.path.basename(d))
            total -= s
    return Result(deleted, total, [os.path.basename(d) for d in held if os.path.abspath(d) not in keep_abs], total > max_bytes)
