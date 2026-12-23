#!/usr/bin/env python3
"""
car_scan - leitor OBD2 para adaptadores ELM327 (Bluetooth, USB ou Wi-Fi). Mesma logica do app Android.

Exemplos:
  python obd_scan.py --port COM5                   # leitura padrao (renault): todos os sinais, gravando; Enter marca o giro
  python obd_scan.py --port COM5 info              # tensao, protocolo, VIN, status da luz de injecao
  python obd_scan.py --port COM5 dtc               # codigos de falha (gravados, pendentes, permanentes)
  python obd_scan.py --port COM5 freeze            # "foto" dos sensores no momento da falha
  python obd_scan.py --port COM5 live              # sensores ao vivo (grava em disco)
  python obd_scan.py --port COM5 preparar          # com o carro funcionando: descobre os sinais da partida
  python obd_scan.py --port COM5 partida           # grava a partida; Enter marca o giro
  python obd_scan.py --port COM5 varredura         # descobre todos os sinais (para o modo automatico)
  python obd_scan.py --port COM5 auto --dias 7     # grava sozinho toda vez que o carro for ligado
  python obd_scan.py --port COM5 testar-adaptador  # sinais de clone e se o adaptador faz o que o programa precisa
  python obd_scan.py --port COM5 renault --once    # le os sinais Renault uma vez e sai, sem gravar
  python obd_scan.py --port COM5 modules           # procura outros modulos (ABS, airbag, cambio...)
  python obd_scan.py --port COM5 raw               # comandos livres (AT, modo 21/22...)
  python obd_scan.py sessoes                       # lista as gravacoes guardadas

--port aceita: COM5 (Windows), /dev/rfcomm0 (Linux), /dev/tty.OBDII (Mac)
ou socket://192.168.0.10:35000 (ELM327 Wi-Fi / simulador).

Gravacoes: uma pasta por sessao em --pasta (padrao: ~/CarScan/sessoes), com dados.csv, amostras.csv,
eventos.csv, falhas.csv, resumo.txt e sessao.properties. Tudo vai para o disco a cada ciclo.
Somente leitura no carro: nenhum teste de atuador, escrita ou apagamento automatico de falhas
(o comando 'clear' existe, mas so roda depois de voce digitar APAGAR).
"""
import argparse
import dataclasses
import os
import platform
import shutil
import signal
import sys
import threading
import time

from carscan import adapter_check, crank, discovery, fast_read, obd, spin
from carscan.auto import AutoRecorder, AutoSettings
from carscan.elm import Elm327, QueryStatus, SerialTransport, TransportError
from carscan.obd import PIDS, RENAULT_BY_DID, fmt
from carscan.session import Cell, Column, Outcome, SessionStore

SCREEN_S = 0.5  # intervalo minimo entre atualizacoes da tabela na tela (a gravacao nao espera por ela)
DEFAULT_HOME = os.path.join(os.path.expanduser("~"), "CarScan")


# ----------------------------------------------------------------------------
# Infraestrutura
# ----------------------------------------------------------------------------
class Stop:
    """Ctrl+C pede parada limpa (fecha os arquivos). Um segundo Ctrl+C interrompe na hora."""

    def __init__(self):
        self.requested = False
        self._old = None

    def __enter__(self):
        def handler(sig, frame):
            if self.requested:
                raise KeyboardInterrupt
            self.requested = True
            print("\nParando... (Ctrl+C de novo para sair na hora)")
        self._old = signal.signal(signal.SIGINT, handler)
        return self

    def __exit__(self, *a):
        signal.signal(signal.SIGINT, self._old)

    def running(self):
        return not self.requested


def open_elm(args):
    """Abre a porta e inicializa o ELM327. Devolve (elm, versao, resposta do 0100)."""
    elm = Elm327(SerialTransport(args.port, args.baud), verbose=args.verbose)
    try:
        version, first = elm.init()
    except Exception:
        elm.close()
        raise
    return elm, version, first


class Connector:
    """Abre o adaptador de novo apos uma queda, fechando antes a porta antiga (no Windows a COM nao abre duas vezes)."""

    def __init__(self, args, elm=None, quiet=False):
        self.args, self.elm, self.quiet, self.version = args, elm, quiet, ""

    def __call__(self):
        if self.elm is not None:
            self.elm.close()
            self.elm = None
        if not self.quiet:
            print("Conexão caiu; tentando reconectar...")
        try:
            self.elm, self.version, _ = open_elm(self.args)
        except (OSError, TransportError):
            return None
        except Exception as e:
            if type(e).__name__ != "SerialException":
                raise
            return None
        if not self.quiet:
            print("Reconectado.")
        return self.elm


def meta(elm, args, version):
    return {"protocol": elm.protocol, "adapter": version, "port": args.port,
            "device": platform.node(), "os": f"{platform.system()} {platform.release()}", "programa": "desktop"}


def store_of(args):
    return SessionStore(args.pasta)


def cache_of(args):
    return discovery.DiscoveryCache(os.path.join(os.path.dirname(os.path.abspath(args.pasta)), "capacidades.properties"))


def good_start_of(args):
    return spin.GoodStart(os.path.join(os.path.dirname(os.path.abspath(args.pasta)), "partida_boa.properties"))


def recover(store):
    for s in store.recover_incomplete():
        print(f"Gravação interrompida recuperada (dados preservados): {s.dir}")


class AttemptKeys:
    """Le o teclado numa thread: Enter liga/desliga a marcacao de tentativa; ao fechar pergunta se pegou.
    Com recorder (automatico), a marcacao passa pelo gravador: sem gravacao em andamento, o primeiro Enter arma
    (abre a gravacao na hora) e o segundo encerra a janela marcada; o resultado vai para a gravacao certa pela
    chave da tentativa. Enter vazio com resultado pendente marca uma nova tentativa (a sem resposta fica protegida)."""

    def __init__(self, get_session, recorder=None):
        self.get_session = get_session
        self.recorder = recorder
        # fila (a mais recente por ultimo, ate 5) de (destino, chave/tentativa, nome) aguardando o resultado, mesmo
        # depois do fim da gravacao; respondida a mais recente, pergunta a anterior
        self.pending = []
        self.thread = threading.Thread(target=self._loop, daemon=True)

    def start(self):
        self.thread.start()
        return self

    def _loop(self):
        while True:
            try:
                line = sys.stdin.readline()
            except Exception:
                return
            if not line:
                return
            self.handle(line.strip().lower())

    def _add_pending(self, item):
        self.pending = [p for p in self.pending if p[1] != item[1] or p[0] is not item[0]] + [item]
        del self.pending[:-5]

    def handle(self, ans):
        if self.pending and ans:
            o = {"p": Outcome.STARTED, "n": Outcome.NOT_STARTED, "i": Outcome.INCONCLUSIVE}.get(ans[:1])
            if o is None:
                print("Responda p (pegou), n (não pegou) ou i (inconclusivo) e Enter (Enter vazio marca nova partida).")
                return
            target, key, name = self.pending.pop()
            saved = target.set_outcome(key, o)
            print(f">>> Tentativa {name}: {o}" + ("" if saved else " (NÃO gravado: gravação não encontrada)"))
            if self.pending:
                print(f">>> Tentativa {self.pending[-1][2]} ainda sem resposta: o motor pegou? p / n / i (Enter)")
            return
        if self.recorder is not None:
            kind, name, key = self.recorder.mark()
            if kind == "ARMED":
                print(">>> PARTIDA MARCADA sem gravação em andamento: a gravação começa já (ou na próxima conexão). "
                      "Enter de novo ao soltar a chave.")
            elif kind == "STARTED":
                print(f">>> GIRO MARCADO ({name}). Enter de novo ao soltar a chave.")
            else:
                self._add_pending((self.recorder, key, name))
                print(f">>> Fim da marcação ({name}). O motor pegou? p = pegou, n = não pegou, i = inconclusivo (Enter)")
            return
        s = self.get_session()
        if s is None or s.closed:
            return
        aid = s.toggle_attempt()
        if aid:
            print(f">>> GIRO MARCADO ({aid}). Enter de novo ao soltar a chave.")
        else:
            last = s.last_attempt
            if last:
                self._add_pending((s, last.id, last.id))
            print(">>> Fim da marcação. O motor pegou? p = pegou, n = não pegou, i = inconclusivo (Enter)")


def take(s, cells, cid, unit, q, value):
    s.sample(cid, unit, q.status, value, q)
    cells[cid] = Cell(value, q.status)
    if q.status == QueryStatus.TRANSPORT_ERROR:
        raise TransportError(q.error or "porta")


def record(elm, args, version, kind, cols, body):
    """Abre uma sessao antes de ler e garante que ela seja fechada, mesmo se a comunicacao cair."""
    store = store_of(args)
    recover(store)
    s = store.start(kind, cols, meta(elm, args, version))
    reason, complete = "parado pelo usuário", True
    try:
        with Stop() as stop:
            body(s, stop)
    except KeyboardInterrupt:
        reason = "interrompido (Ctrl+C)"
    except Exception as e:
        complete = False
        io = isinstance(e, (TransportError, OSError))
        reason = f"conexão perdida: {e}" if io else f"erro: {e}"
        s.event("DISCONNECT" if io else "ERROR", repr(e))
        print(f"Erro: {e}. As leituras até aqui foram salvas.")
    finally:
        s.close(reason, complete)
        print(f"\nGravado em {s.dir}")
    return s


# ----------------------------------------------------------------------------
# Comandos
# ----------------------------------------------------------------------------
def cmd_info(elm, args, version):
    print(f"Protocolo:        {elm.protocol_name()}")
    q, v = elm.adapter_voltage()
    print(f"Tensao bateria:   {fmt(v) if v is not None else q.status} V  (medida no pino 16 pelo ELM327)")
    if v is not None:
        if v < 12.2:
            print("                  -> baixa com motor desligado (bateria fraca/descarregada?)")
        elif v > 14.8:
            print("                  -> alta: verificar regulador do alternador")
    print(f"VIN (chassi):     {obd.read_vin(elm) or 'nao informado'}")
    for pid in (0x01, 0x03):
        r = obd.query_pid(elm, pid)
        print(f"{r.reading[0]}: {r.reading[1]}" if r.reading else f"01{pid:02X}: {r.status}")
    pids = obd.supported_pids(elm)
    print(f"\nPIDs suportados pela ECU do motor ({len(pids)}):")
    for p in pids:
        print(f"  01{p:02X}  {PIDS.get(p, ('(sem decodificacao)',))[0]}")


def cmd_dtc(elm, args, version):
    labels = {"03": "GRAVADOS (confirmados)", "07": "PENDENTES (falha detectada, ainda nao confirmada)",
              "0A": "PERMANENTES", "0101": "STATUS DA LUZ DE INJECAO", "0202": "FREEZE FRAME (codigo que o gerou)"}
    last = None
    for r in obd.dtc_snapshot(elm, 5000):
        if r.mode != last:
            print(f"\n{labels[r.mode]}:")
            last = r.mode
        if r.status != QueryStatus.OK:
            print(f"  sem resposta ({r.status}{': ' + r.error if r.error else ''})")
        else:
            print(f"  modulo {r.ecu}: {', '.join(r.codes) if r.codes else 'nenhum'}")
    print("\n(nenhum código foi apagado)")
    print("\nDica: use também 'modules' para ver falhas do imobilizador, ABS etc.")


def cmd_freeze(elm, args, version):
    data = obd.first_ecu(elm.query("020200"), 0x42)
    if not data or len(data) < 5 or (data[3] == 0 and data[4] == 0):
        print("Nenhum freeze frame gravado.")
        return
    print(f"Freeze frame gerado pelo codigo {obd.dtc_to_str(data[3], data[4])}:")
    for p in obd.supported_pids(elm, mode=2):
        r = obd.read_pid(elm, p, mode=2)
        if r:
            print(f"  {r[0]:<36} {fmt(r[1])} {r[2]}")


def cmd_live(elm, args, version):
    if args.pids:
        pids = [int(p, 16) for p in args.pids.split(",")]
    else:
        pids = [p for p in obd.supported_pids(elm) if p in PIDS or p == 0x03]
    cols = [Column("tensao_adaptador", "Tensão adaptador ATRV", "V")] + [
        Column(f"pid_01{p:02X}", PIDS.get(p, ("Sistema combustivel" if p == 0x03 else f"01{p:02X}",))[0],
               PIDS[p][1] if p in PIDS else "") for p in pids]
    if elm.is_can11:
        if not elm.speed.measured:
            print(fast_read.measure(elm).note)
        obd.select_renault(elm)
    print(f"Lendo {len(pids)} sensores. Ctrl+C para parar.")

    def body(s, stop):
        while stop.running():
            t0 = time.time()
            wall, ms = s.wall_ms(), s.elapsed_ms()
            cells, lines = {}, []
            try:
                q, v = elm.adapter_voltage()
                take(s, cells, "tensao_adaptador", "V", q, v)
                lines.append(f"{'Tensao bateria (ATRV)':<36} {fmt(v) if v is not None else q.status} V")
                for p, col in zip(pids, cols[1:]):
                    if not stop.running():
                        break
                    r = obd.query_pid(elm, p)
                    take(s, cells, col.id, col.unit, r.query, r.reading[1] if r.reading else None)
                    lines.append(f"{col.label:<36} {fmt(r.reading[1]) if r.reading else r.status} {col.unit if r.reading else ''}")
            finally:
                s.row(cells, wall, ms)
            print("\033[2J\033[H" + f"car_scan - ao vivo ({time.time() - t0:.1f}s por ciclo, Ctrl+C para parar)\n")
            print("\n".join(lines))
            left = args.interval - (time.time() - t0)
            if left > 0:
                time.sleep(left)

    s = record(elm, args, version, "aovivo", cols, body)
    if args.csv:
        shutil.copyfile(os.path.join(s.dir, "dados.csv"), args.csv)
        print(f"Copiado para {args.csv}")


def cmd_prepare(elm, args, version):
    print("Preparando o modo Partida (somente leitura). Ideal: motor funcionando ou chave ligada.\n")
    c = discovery.run(elm, read_vin=True)
    if not cache_of(args).save(c):
        print("Atenção: esta preparação achou menos sinais que a anterior (ou não terminou). "
              "A anterior foi mantida; esta ficou guardada à parte.")
    print(f"Protocolo {c.protocol}. PIDs de partida suportados: " +
          ", ".join(f"01{p:02X}" for p in discovery.CRANK_PIDS if p in c.pids or p == 0x0C))
    print(f"Sinais Renault que responderam ({len(c.dids)}):")
    for d in c.dids:
        for sig in RENAULT_BY_DID.get(d, []):
            print(f"  22{d}  {sig.name}")
    if c.failed:
        print("Não responderam (não serão lidos na Partida):")
        for k, v in c.failed.items():
            print(f"  {k}: {v}")
    print("\nFalhas atuais (referência com o carro bom; nada é apagado):")
    for r in obd.dtc_snapshot(elm):
        where = f"@{r.ecu}" if r.ecu else ""
        print(f"  {r.mode}{where}: " + ((" ".join(r.codes) or "nenhuma") if r.status == QueryStatus.OK else str(r.status)))
    print("\nPronto. O modo partida vai usar essa lista e já começar gravando.")


def cmd_full_scan(elm, args, version):
    print("Varredura completa (somente leitura). Com o carro funcionando; pode levar até 1 minuto...\n")
    c = discovery.run(elm, timeout_ms=400, budget_ms=90_000, read_vin=True, full=True)
    saved = cache_of(args).save(c, discovery.SLOT_FULL)
    print(f"PIDs padrão: {len(c.pids)}. Sinais Renault que responderam: {len(c.dids)} de {len(RENAULT_BY_DID)}.")
    for d in c.dids:
        for sig in RENAULT_BY_DID.get(d, []):
            print(f"  22{d}  {sig.name}")
    if not saved:
        print("Esta varredura achou menos sinais que a anterior; a anterior foi mantida.")
    print("\nO modo automático vai usar essa lista.")


def cmd_check_adapter(elm, args, version):
    print("Testando o adaptador (só comandos de leitura)...\n")
    for line in adapter_check.run(elm).lines():
        print(line)


def cmd_crank(elm, args, version):
    c = cache_of(args).get(elm.protocol, ecu=elm.ecu_signature)
    if c is None:
        # sem a preparacao, a varredura completa do modo Renault ja tem os sinais da partida
        c = cache_of(args).get(elm.protocol, discovery.SLOT_FULL, elm.ecu_signature)
        if c is not None:
            c = dataclasses.replace(c, dids=[d for d in c.dids if d in discovery.CRANK_DIDS])
    if c is None:
        print("Sem preparação salva: gravando só rotação e tensão, para não perder o início da partida.\n"
              "Rode 'preparar' com o carro funcionando para incluir os outros sinais.")
        c = discovery.Capabilities.minimal(elm.protocol)
    if elm.is_can11 and c.dids and not obd.select_renault(elm):
        print("Aviso: o adaptador não confirmou o cabeçalho 7E0.")
    store = store_of(args)
    recover(store)
    m = meta(elm, args, version)
    m["capacidades"] = c.saved_at
    s = store.start("partida", crank.columns(c), m)
    s.event("PROFILE", f"Partida rápida; DIDs {' '.join(c.dids)}; sem resposta: " +
            " ".join(f"{k}={v}" for k, v in c.failed.items()))
    names = [sig.name for d in c.dids for sig in RENAULT_BY_DID.get(d, [])]
    print("MODO PARTIDA / VIGIA (gravando em disco)\n"
          "Pode deixar ligado enquanto desliga e religa o carro: a ECU sumir com a chave desligada é normal.\n"
          "1. Aperte Enter no momento em que girar a chave.\n"
          "2. Aperte Enter de novo ao soltar e responda se pegou (p/n/i).\n"
          "3. Ctrl+C quando terminar.\n" + (f"Sinais Renault: {', '.join(names)}\n" if names else ""))
    AttemptKeys(lambda: s).start()
    conn = Connector(args, elm)
    with Stop() as stop:
        report = crank.CrankCapture(elm, s, c, reconnect=conn, dtc_snapshots=True, good_start=good_start_of(args),
                                    on_spin=lambda sp, l: print("\n" + "\n".join(l) + "\n")).run(stop.running, print)
    print("")
    for line in report.summary():
        print(line)
    print(f"\nGravado em {s.dir}")
    if conn.elm is not None and conn.elm is not elm:
        conn.elm.close()


def full_caps(elm, args):
    """Sinais da varredura completa guardada; na primeira vez, varre agora (uns 15 s) e guarda. None se Ctrl+C."""
    cache = cache_of(args)
    c = cache.get(elm.protocol, discovery.SLOT_FULL, elm.ecu_signature)
    if c is not None and not c.aborted:
        return c
    print("Primeira vez neste carro: descobrindo todos os sinais que a central responde (só leitura, até 1 minuto)...")
    with Stop() as stop:
        c = discovery.run(elm, timeout_ms=400, budget_ms=90_000, read_vin=True, full=True,
                          keep_going=lambda: not getattr(stop, "requested", False))
        if getattr(stop, "requested", False):
            return None
    # sem nenhum sinal, a central pode so nao ter respondido agora: nao guarda, para tentar de novo na proxima
    if c.dids:
        cache.save(c, discovery.SLOT_FULL)
    return c


def cmd_renault(elm, args, version):
    """Leitura padrao: RPM, tensoes, PIDs padrao e todos os sinais da injecao Renault Duster (OBDb, CC BY-SA 4.0) numa
    gravacao so. O que muda rapido e lido mais vezes; Enter marca o giro."""
    if args.once:
        if not elm.is_can11:
            print(f"Os comandos Renault só funcionam em rede CAN 11 bits (protocolo {elm.protocol}).")
            return
        obd.select_renault(elm)
        for did, sigs in RENAULT_BY_DID.items():
            r = obd.query_renault(elm, did)
            if r.status == QueryStatus.TRANSPORT_ERROR:
                raise TransportError(r.query.error or "porta")
            for sig in sigs if r.status == QueryStatus.OK else ():
                x = r.values.get(sig)
                print(f"  22{did}  {sig.name:<50} {fmt(x) if x is not None else r.status_of(sig)} {sig.unit}")
        obd.reset_headers(elm)
        return
    store = store_of(args)
    recover(store)
    c = full_caps(elm, args)
    if c is None:
        return
    if not c.dids:
        print("A injeção não respondeu aos sinais Renault; gravando os sensores padrão.")
    if not elm.speed.measured:
        print(fast_read.measure(elm).note)
    if elm.is_can11 and not obd.select_renault(elm):
        print("Aviso: o adaptador não confirmou o cabeçalho 7E0.")
    m = meta(elm, args, version)
    m.update(capacidades=c.saved_at, ecu=elm.ecu_signature)
    s = store.start("renault", crank.columns(c, True), m)
    s.event("PROFILE", f"Renault (leitura completa); DIDs {' '.join(c.dids)}; sem resposta: " +
            " ".join(f"{k}={v}" for k, v in c.failed.items()))
    keys = AttemptKeys(lambda: s).start()
    conn = Connector(args, elm)
    cap = crank.CrankCapture(elm, s, c, reconnect=conn, dtc_snapshots=True, complete=True, good_start=good_start_of(args))
    shown = [0.0]

    def screen(_line):
        now = time.monotonic()
        if now - shown[0] < SCREEN_S:
            return
        shown[0] = now
        # a tela e redesenhada: a pergunta e a marcacao ficam no cabecalho para nao sumirem
        if s.attempt_id:
            hint = f">>> GIRO MARCADO ({s.attempt_id}). Enter de novo ao soltar a chave."
        elif keys.pending:
            hint = f">>> Tentativa {keys.pending[-1][2]}: o motor pegou? p = pegou, n = não pegou, i = inconclusivo (Enter)"
        else:
            hint = "Vai dar partida? Enter ao girar a chave."
        print("\033[2J\033[H" + f"RENAULT - LEITURA COMPLETA (gravando; Ctrl+C termina)\n{hint}\n" + "".join(t + "\n" for t in cap.last_spin) + f"\n{cap.table()}\n\n"
              "Dados: OBDb (CC BY-SA 4.0)")

    with Stop() as stop:
        report = cap.run(stop.running, screen)
    print("")
    for line in report.summary():
        print(line)
    print(f"\nGravado em {s.dir}")
    if conn.elm is not None and conn.elm is not elm:
        conn.elm.close()
    elif cap.elm is elm and report.complete:
        obd.reset_headers(elm)


RENAULT_MODULES = {
    "7E0": ("7E8", "Injecao (motor)"), "7E1": ("7E9", "Cambio automatico"),
    "740": ("760", "ABS/ESP"), "742": ("762", "Direcao eletrica"),
    "743": ("763", "Painel de instrumentos"), "744": ("764", "Ar-condicionado"),
    "745": ("765", "UCH (carroceria/imobilizador)"), "752": ("772", "Airbag"),
    "74D": ("76D", "Sensor de estacionamento"),
}


def _try_module(elm, tx, rx):
    elm.send(f"ATSH{tx}")
    elm.send(f"ATCRA{rx}")
    for req, ok in (("3E00", 0x7E), ("1081", 0x50), ("10C0", 0x50)):
        for data in elm.query(req, 1000).values():
            if data and data[0] in (ok, 0x7F):
                return True
    return False


def _module_dtcs(elm):
    """Le falhas pelos servicos UDS (19) e KWP2000 (17/18) - somente leitura."""
    for req, pos in (("1902FF", 0x59), ("1902AF", 0x59), ("17FF00", 0x57), ("1800FF00", 0x58)):
        for data in elm.query(req, 2000).values():
            if not data or data[0] != pos:
                continue
            codes = []
            if pos == 0x59:
                body = data[3:]
                for i in range(0, len(body) - 3, 4):
                    codes.append(f"{obd.dtc_to_str(body[i], body[i + 1])}-{body[i + 2]:02X} (status {body[i + 3]:02X})")
            else:
                body = data[2:]
                for i in range(0, len(body) - 2, 3):
                    codes.append(f"{obd.dtc_to_str(body[i], body[i + 1])} (status {body[i + 2]:02X})")
            return req, codes
    return None, None


def cmd_modules(elm, args, version):
    if not elm.is_can:
        print("A varredura de modulos so funciona em carros com rede CAN.")
        return
    print("Procurando modulos (enderecos conhecidos Renault/Dacia)...")
    found = []
    for tx, (rx, name) in RENAULT_MODULES.items():
        ok = _try_module(elm, tx, rx)
        print(f"  {tx}->{rx}  {name:<30} {'RESPONDEU' if ok else '-'}")
        if ok:
            found.append((tx, rx, name))
    if args.full:
        print("Varredura completa 700-7F7 (demora alguns minutos)...")
        elm.send("ATAR")
        for tx in range(0x700, 0x7F8):
            txs = f"{tx:03X}"
            if txs in RENAULT_MODULES:
                continue
            elm.send(f"ATSH{txs}")
            for ecu, data in elm.query("3E00", 500).items():
                if data and data[0] in (0x7E, 0x7F):
                    print(f"  {txs}->{ecu}  responde")
                    found.append((txs, ecu, f"modulo {txs}"))
    print("\nFalhas por modulo:")
    for tx, rx, name in found:
        elm.send(f"ATSH{tx}")
        elm.send(f"ATCRA{rx}")
        req, codes = _module_dtcs(elm)
        if req is None:
            print(f"  {name}: nao respondeu aos pedidos de falhas")
        else:
            print(f"  {name} (servico {req[:2]}): {', '.join(codes) if codes else 'nenhuma falha'}")
    obd.reset_headers(elm)


def cmd_raw(elm, args, version):
    print("Modo livre: digite comandos (ex.: ATRV, 0105, ATSH7E0, 2101, 22F190). 'sair' para terminar.")
    while True:
        try:
            c = input("elm> ").strip()
        except (EOFError, KeyboardInterrupt):
            break
        if c.lower() in ("sair", "exit", "quit"):
            break
        if c:
            ex = elm.exchange(c.replace(" ", "").upper())
            print("\n".join(ex.lines) + ("" if ex.prompt_received else "\n[sem resposta no prazo]"))
            for ecu, data in elm.parse(ex.lines).items():
                print(f"  [{ecu}] {' '.join(f'{b:02X}' for b in data)}")


def cmd_clear(elm, args, version):
    print("ATENCAO: apagar os codigos tambem apaga o freeze frame e os testes de prontidao.")
    print("Anote os codigos antes (comando 'dtc' e 'freeze').")
    if input("Digite APAGAR para confirmar: ").strip() != "APAGAR":
        print("Cancelado.")
        return
    print(elm.send("04"))


def cmd_sessions(args):
    store = store_of(args)
    recover(store)
    items = store.list()
    if not items:
        print(f"Nenhuma gravação em {args.pasta}")
        return
    for s in items:
        print(f"{s.id:<40} {s.status:<11} {s.end_reason or ''}")
    print(f"\nPasta: {args.pasta}")


def cmd_auto(args):
    """Gravacao automatica: tenta abrir a porta a cada minuto, espera a central e grava ate o carro desligar."""
    store = store_of(args)
    recover(store)
    cache = cache_of(args)
    cfg = AutoSettings(retention_days=args.dias, max_bytes=args.mb * 1024 * 1024)
    conn = Connector(args, quiet=True)

    print(f"Modo automático: guarda {cfg.retention_days} dias / {args.mb} MB em {args.pasta} "
          "(gravações com tentativa que não pegou, perda da central ou incompletas não são apagadas).\n"
          "Deixe o adaptador no carro e este programa aberto. Conectado, ele fica de vigia e grava quando a central "
          "responde, quando você marca a partida ou quando a tensão cai como na partida.\n"
          "Enter marca o giro da partida (e pergunta se pegou), mesmo antes de a central responder. Ctrl+C desliga.\n")
    print("Dica: rode 'varredura' uma vez com o carro funcionando para gravar todos os sinais.\n")
    with Stop() as stop:
        rec = AutoRecorder(conn, store, cache, lambda: cfg, stop.running,
                           status=lambda t: print(f"[auto] {t}"),
                           meta=lambda: {"adapter": conn.version, "port": args.port,
                                         "device": platform.node(), "programa": "desktop"},
                           on_report=lambda s, r: print("\n".join(r.summary()) + f"\nGravado em {s.dir}\n"),
                           on_cycle=print if args.verbose else (lambda t: None), good_start=good_start_of(args))
        AttemptKeys(lambda: rec.current, rec).start()
        try:
            rec.run_loop()
        finally:
            if conn.elm is not None:
                conn.elm.close()


def main(argv=None):
    ap = argparse.ArgumentParser(description="Leitor OBD2 para ELM327 (somente leitura)")
    ap.add_argument("--port", help="COM5, /dev/rfcomm0 ou socket://host:porta")
    ap.add_argument("--baud", type=int, default=38400)
    ap.add_argument("--pasta", default=os.path.join(DEFAULT_HOME, "sessoes"), help="onde guardar as gravações")
    ap.add_argument("-v", "--verbose", action="store_true", help="mostra os comandos trocados com o ELM327")
    ap.set_defaults(once=False)
    sub = ap.add_subparsers(dest="cmd", help="sem comando = renault, a leitura completa")
    sub.add_parser("info")
    sub.add_parser("dtc")
    sub.add_parser("freeze")
    lv = sub.add_parser("live")
    lv.add_argument("--pids", help="lista de PIDs em hexa, ex.: 0C,0D,05,42,14")
    lv.add_argument("--csv", help="copia a tabela (dados.csv) para este arquivo no fim")
    lv.add_argument("--interval", type=float, default=0, help="segundos minimos por ciclo (0 = o mais rapido possivel)")
    md = sub.add_parser("modules")
    md.add_argument("--full", action="store_true", help="varre todos os enderecos 700-7F7")
    sub.add_parser("partida", help="grava a partida (Enter marca o giro)")
    sub.add_parser("preparar", help="com o carro funcionando: descobre os sinais para a partida")
    sub.add_parser("varredura", help="descobre todos os sinais (usado pelo modo automatico)")
    sub.add_parser("testar-adaptador", help="sinais de clone e compatibilidade do adaptador")
    au = sub.add_parser("auto", help="grava sozinho sempre que o carro for ligado")
    au.add_argument("--dias", type=int, default=7, choices=(3, 7, 15, 30), help="apaga gravações mais velhas que isso")
    au.add_argument("--mb", type=int, default=500, choices=(200, 500, 1000, 2000), help="espaço máximo das gravações")
    rn = sub.add_parser("renault", help="leitura padrao: todos os sinais da injecao Renault Duster (OBDb) e os sensores comuns")
    rn.add_argument("--once", action="store_true", help="le uma vez e sai, sem gravar")
    sub.add_parser("raw")
    sub.add_parser("clear")
    sub.add_parser("sessoes", help="lista as gravações guardadas")
    args = ap.parse_args(argv)
    args.cmd = args.cmd or "renault"

    if args.cmd == "sessoes":
        return cmd_sessions(args)
    if not args.port:
        ap.error("--port é obrigatório para este comando")
    if args.cmd == "auto":
        return cmd_auto(args)

    elm, version, first = open_elm(args)
    try:
        print(f"Adaptador: {version}")
        if elm.init_issues:
            print("Aviso: o adaptador não confirmou: " + "; ".join(elm.init_issues))
        if not elm.ecu_responded:
            print(f"Aviso: o carro nao respondeu ao pedido inicial ({' '.join(first)}). Ignicao ligada?")
        {"info": cmd_info, "dtc": cmd_dtc, "freeze": cmd_freeze, "live": cmd_live, "modules": cmd_modules,
         "partida": cmd_crank, "preparar": cmd_prepare, "varredura": cmd_full_scan,
         "testar-adaptador": cmd_check_adapter, "renault": cmd_renault, "raw": cmd_raw,
         "clear": cmd_clear}[args.cmd](elm, args, version)
    finally:
        elm.close()


if __name__ == "__main__":
    main()
