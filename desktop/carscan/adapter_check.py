"""Teste do adaptador (mesma logica do AdapterCheck.kt). So comandos de leitura do ELM327 e um 0100:
nada e gravado na memoria do adaptador (nao usa ATPP, AT@3 nem protocolo salvo)."""
import re
from dataclasses import dataclass, field

from . import obd

GENUINE_VERSIONS = ("1.0", "1.0a", "1.1", "1.2", "1.2a", "1.3", "1.3a", "1.4", "1.4b", "2.0", "2.1", "2.2", "2.3")
READ_ONLY = (("AT@1", "1.0"), ("ATRV", "1.0"), ("ATPPS", "1.1"), ("AT@2", "1.3"), ("ATIGN", "1.4"), ("ATRD", "1.4"))

STN, CLONE_CERTAIN, CLONE_LIKELY, NO_CLONE_SIGNS, UNKNOWN = "STN", "CLONE_CERTAIN", "CLONE_LIKELY", "NO_CLONE_SIGNS", "UNKNOWN"


@dataclass
class Report:
    id_text: str
    version: str
    verdict: str
    findings: list
    needs: dict = field(default_factory=dict)
    latency_ms: int = None

    @property
    def app_compatible(self):
        return all(self.needs.values())

    def lines(self):
        out = [f"Adaptador: {self.id_text}"]
        v = self.version or "?"
        out.append({
            STN: "Chip STN (OBDLink ou similar): não é um ELM327, mas é compatível e costuma ser melhor.",
            CLONE_CERTAIN: f"É um clone: informa a versão {v}, que a Elm Electronics nunca lançou.",
            CLONE_LIKELY: f"Provável clone: recusa comandos que a versão {v} original aceita.",
            NO_CLONE_SIGNS: "Nenhum sinal de clone encontrado (isso não prova que é original: clones bons existem).",
            UNKNOWN: "Não deu para identificar a versão.",
        }[self.verdict])
        out += [f"  - {f}" for f in self.findings]
        out.append("Para o Car Scan: " + ("faz tudo o que o programa precisa." if self.app_compatible else "falta algo importante:"))
        out += [f"  - não funcionou: {k}" for k, ok in self.needs.items() if not ok]
        if self.latency_ms is not None:
            out.append(f"Tempo de resposta do 0100: {self.latency_ms} ms" +
                       (" (lento; a partida terá menos leituras por segundo)" if self.latency_ms > 300 else ""))
        return out


def parse_version(text):
    m = re.search(r"v(\d+\.\d+[a-z]?)", text, re.IGNORECASE)
    return m.group(1).lower() if m else None


def _accepted(lines):
    return bool(lines) and not any(l.strip() == "?" for l in lines)


def _version_number(v):
    letter = v[-1] if v and v[-1].isalpha() else None
    try:
        num = float(v.rstrip("abcdefghijklmnopqrstuvwxyz"))
    except ValueError:
        num = 0.0
    return num + ((ord(letter) - ord("a") + 1) * 0.001 if letter else 0.0)


def _needs(elm):
    m = {"ATRV (tensão)": elm.adapter_voltage()[0].ok, "ATDPN (protocolo)": _accepted(elm.send("ATDPN", 1000))}
    if elm.is_can11:
        m["ATSH/ATCRA (sinais Renault)"] = obd.select_renault(elm)
        obd.reset_headers(elm)
    m["0100 (central responde)"] = elm.request("0100", 2000).ok
    return m


def _latency(elm):
    q = elm.request("0100", 2000)
    return q.latency_ms if q.ok else None


def run(elm):
    ident = " ".join(elm.send("ATI", 2000)).strip()
    findings = []
    sti = elm.send("STI", 1000)
    if _accepted(sti) and any(l.upper().startswith("STN") for l in sti):
        return Report(f"{ident} / {' '.join(sti)}", parse_version(ident), STN, [], _needs(elm), _latency(elm))
    version = parse_version(ident)
    if version is None:
        verdict = UNKNOWN
    elif version not in GENUINE_VERSIONS:
        verdict = CLONE_CERTAIN
        findings.append(f"Versões oficiais: {', '.join(GENUINE_VERSIONS)}.")
    else:
        v = _version_number(version)
        rejected = [cmd for cmd, since in READ_ONLY if _version_number(since) <= v and not _accepted(elm.send(cmd, 1000))]
        if rejected:
            findings.append(f"Recusou: {', '.join(rejected)} (respondeu \"?\").")
        desc = " ".join(elm.send("AT@1", 1000))
        if _accepted([desc]) and "OBD" not in desc.upper():
            findings.append(f"Descrição (AT@1) diferente da original: \"{desc}\".")
        verdict = CLONE_LIKELY if rejected else NO_CLONE_SIGNS
        if version.startswith("2."):
            findings.append("Para versões 2.x o teste só confere comandos da série 1.x.")
    return Report(ident, version, verdict, findings, _needs(elm), _latency(elm))
