"""Limite de armazenamento (mesma logica do Retention.kt): apaga gravacoes mais velhas que max_days e,
se ainda passar de max_bytes, as mais antigas ate caber. Nunca apaga as pastas em keep."""
import os
import shutil
import time
from dataclasses import dataclass


@dataclass
class Result:
    deleted: list
    kept_bytes: int


def _files(d):
    for base, _, names in os.walk(d):
        for n in names:
            yield os.path.join(base, n)


def size(d):
    return sum(os.path.getsize(f) for f in _files(d))


def _last_modified(d):
    return max((os.path.getmtime(f) for f in _files(d)), default=os.path.getmtime(d))


def prune(root, max_days, max_bytes, now_ms=None, keep=()):
    now = (now_ms if now_ms is not None else time.time() * 1000) / 1000
    keep_abs = {os.path.abspath(k) for k in keep}
    if not os.path.isdir(root):
        return Result([], 0)
    dirs = [os.path.join(root, n) for n in os.listdir(root)]
    dirs = sorted((d for d in dirs if os.path.isdir(d) and os.path.abspath(d) not in keep_abs), key=_last_modified)
    deleted, remaining = [], []
    for d in dirs:
        if now - _last_modified(d) > max_days * 86400:
            shutil.rmtree(d, ignore_errors=True)
            if not os.path.exists(d):
                deleted.append(os.path.basename(d))
        else:
            remaining.append(d)
    total = sum(size(d) for d in remaining) + sum(size(k) for k in keep_abs if os.path.isdir(k))
    for d in remaining:
        if total <= max_bytes:
            break
        s = size(d)
        shutil.rmtree(d, ignore_errors=True)
        if not os.path.exists(d):
            deleted.append(os.path.basename(d))
            total -= s
    return Result(deleted, total)
