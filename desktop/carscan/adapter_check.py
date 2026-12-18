"""Teste do adaptador (mesma logica do AdapterCheck.kt). So comandos de leitura do ELM327, um 0100 e, no fim, o
ATLP (modo de economia, que nao grava nada: o adaptador acorda com o proximo comando e e reiniciado com ATZ).
Nada e gravado na memoria do adaptador (nao usa ATPP, AT@3 nem protocolo salvo)."""
import re
import time
from dataclasses import dataclass, field

from . import obd
from .elm import text_status

GENUINE_VERSIONS = ("1.0", "1.0a", "1.1", "1.2", "1.2a", "1.3", "1.3a", "1.4", "1.4b", "2.0", "2.1", "2.2", "2.3")
READ_ONLY = (("AT@1", "1.0"), ("ATRV", "1.0"), ("ATPPS", "1.1"), ("AT@2", "1.3"), ("ATIGN", "1.4"), ("ATRD", "1.4"))

STN, CLONE_CERTAIN, CLONE_LIKELY, NO_CLONE_SIGNS, UNKNOWN = "STN", "CLONE_CERTAIN", "CLONE_LIKELY", "NO_CLONE_SIGNS", "UNKNOWN"
LP_NOT_SUPPORTED, LP_ACCEPTED, LP_NO_WAKE = "NOT_SUPPORTED", "ACCEPTED", "NO_WAKE"


@dataclass
class Report:
    id_text: str
    version: str
    verdict: str
    findings: list
    needs: dict = field(default_factory=dict)
    latency_ms: int = None          # mediana do 0100
    latency_p95_ms: int = None
    latency_samples: int = 0
    ignition: str = None            # ATIGN, so informativo
    low_power: str = None           # resultado do ATLP

    @property
    def app_compatible(self):
        return all(self.needs.values())

    def lines(self):
        out = [f"Adaptador: {self.id_text}"]
        v = self.version or "?"
        out.append({
            STN: "Chip STN (OBDLink ou similar): não é um ELM327, mas é compatível e costuma ser melhor.",
            CLONE_CERTAIN: f"Firmware não oficial: informa a versão {v}, que a Elm Electronics nunca lançou "
                           "(é forte indício de clone, mas o teste não examina o hardware).",
            CLONE_LIKELY: f"Provável clone: recusa comandos que a versão {v} original aceita.",
            NO_CLONE_SIGNS: "Nenhum sinal de clone encontrado (isso não prova que é original: clones bons existem).",
            UNKNOWN: "Não deu para identificar a versão.",
        }[self.verdict])
        out += [f"  - {f}" for f in self.findings]
        out.append("Para o Car Scan: " + ("faz tudo o que o programa precisa." if self.app_compatible else "falta algo importante:"))
        out += [f"  - não funcionou: {k}" for k, ok in self.needs.items() if not ok]
        if self.latency_ms is not None:
            p95 = self.latency_p95_ms if self.latency_p95_ms is not None else self.latency_ms
            out.append(f"Tempo de resposta do 0100: mediana {self.latency_ms} ms, p95 {p95} ms ({self.latency_samples} pedidos)" +
                       (" (lento; a partida terá menos leituras por segundo)" if p95 > 300 else ""))
        if self.low_power == LP_NOT_SUPPORTED:
            out.append("Modo de economia (ATLP): não reconhece. Este adaptador não dorme por comando; com o carro parado "
                       "por dias, tire-o da tomada ou use um extensor OBD com botão.")
        elif self.low_power == LP_ACCEPTED:
            out.append("Modo de economia (ATLP): aceitou e voltou a responder depois. O comando não grava nada. Se a luz "
                       "apagou por uns 2 s durante o teste, o chip dorme de verdade; o módulo Bluetooth costuma continuar "
                       "ligado, então a economia na bateria do carro é pequena.")
        elif self.low_power == LP_NO_WAKE:
            out.append("Modo de economia (ATLP): aceitou, mas não voltou a responder. Tire e recoloque o adaptador antes "
                       "de usar (nada foi gravado nele).")
        if self.ignition:
            out.append(f"ATIGN (entrada de ignição do adaptador): {self.ignition}. Só informativo: muitos adaptadores não "
                       "ligam esse pino à chave; confira com a chave desligada e ligada antes de confiar.")
        return out


def parse_version(text):
    m = re.search(r"v(\d+\.\d+[a-z]?)", text, re.IGNORECASE)
    return m.group(1).lower() if m else None


def _accepted(ex):
    """Respondeu com prompt, com texto e sem mensagem de erro ('?', ERROR, STOPPED, NO DATA...)."""
    return ex.prompt_received and bool(ex.lines) and text_status(ex.lines) is None


def _accepted_cmd(elm, cmd):
    try:
        return _accepted(elm.exchange(cmd, 1000))
    except Exception:
        return False


def _version_number(v):
    letter = v[-1] if v and v[-1].isalpha() else None
    try:
        num = float(v.rstrip("abcdefghijklmnopqrstuvwxyz"))
    except ValueError:
        num = 0.0
    return num + ((ord(letter) - ord("a") + 1) * 0.001 if letter else 0.0)


def _needs(elm):
    dpn = elm.exchange("ATDPN", 1000)
    m = {"ATRV (tensão)": elm.adapter_voltage()[0].ok,
         "ATDPN (protocolo)": _accepted(dpn) and bool(re.fullmatch(r"A?[0-9A-C]", "".join(dpn.lines).strip().upper()))}
    if elm.is_can11:
        m["ATSH/ATCRA (sinais Renault)"] = obd.select_renault(elm)
        obd.reset_headers(elm)
    m["0100 (central responde)"] = obd.probe_ecu(elm, 2000, obd.RENAULT_RX if elm.is_can11 else None)[0] == obd.ALIVE
    return m


def _latency(elm, n=10):
    """Mediana e p95 de ate n pedidos 0100."""
    lat = []
    for _ in range(n):
        q = elm.request("0100", 2000)
        if q.ok and q.latency_ms is not None:
            lat.append(q.latency_ms)
    if not lat:
        return None, None, 0
    lat.sort()
    return lat[len(lat) // 2], lat[min(len(lat) - 1, (len(lat) * 95 + 99) // 100 - 1)], len(lat)


def _ignition(elm):
    try:
        ex = elm.exchange("ATIGN", 1000)
        return " ".join(ex.lines) if _accepted(ex) else None
    except Exception:
        return None


def run(elm, lp_wait_ms=2500):
    """lp_wait_ms: quanto esperar depois do ATLP (o chip entra no modo de economia ~1 s depois do OK)."""
    r = _checks(elm)
    r.low_power = _low_power(elm, lp_wait_ms)
    return r


def _low_power(elm, wait_ms):
    """ATLP por ultimo: nao grava nada. Depois da espera, o ATZ acorda e reinicia o adaptador (o modo de economia
    desfaz as configuracoes da sessao) e o ATRV confere que ele voltou."""
    try:
        ex = elm.exchange("ATLP", 1000)
        if not _accepted(ex) or not any(l.strip().upper() == "OK" for l in ex.lines):
            return LP_NOT_SUPPORTED
        time.sleep(wait_ms / 1000)
        for _ in range(2):   # o primeiro byte pode so acordar o chip
            try:
                elm.init()
            except Exception:
                pass
            if elm.adapter_voltage()[0].ok:
                return LP_ACCEPTED
        return LP_NO_WAKE
    except Exception:
        return None


def _checks(elm):
    ident = " ".join(elm.send("ATI", 2000)).strip()
    findings = []
    sti = elm.exchange("STI", 1000)
    if _accepted(sti) and any(l.upper().startswith("STN") for l in sti.lines):
        return Report(f"{ident} / {' '.join(sti.lines)}", parse_version(ident), STN, [], _needs(elm), *_latency(elm), _ignition(elm))
    version = parse_version(ident)
    if version is None:
        verdict = UNKNOWN
    elif version not in GENUINE_VERSIONS:
        verdict = CLONE_CERTAIN
        findings.append(f"Versões oficiais: {', '.join(GENUINE_VERSIONS)}.")
    else:
        v = _version_number(version)
        rejected = [cmd for cmd, since in READ_ONLY if _version_number(since) <= v and not _accepted_cmd(elm, cmd)]
        if rejected:
            findings.append(f"Recusou: {', '.join(rejected)} (respondeu \"?\").")
        dex = elm.exchange("AT@1", 1000)
        desc = " ".join(dex.lines)
        if _accepted(dex) and "OBD" not in desc.upper():
            findings.append(f"Descrição (AT@1) diferente da original: \"{desc}\".")
        verdict = CLONE_LIKELY if rejected else NO_CLONE_SIGNS
        if version.startswith("2."):
            findings.append("Para versões 2.x o teste só confere comandos da série 1.x.")
    return Report(ident, version, verdict, findings, _needs(elm), *_latency(elm), _ignition(elm))
