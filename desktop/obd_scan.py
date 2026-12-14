#!/usr/bin/env python3
"""
car_scan - leitor OBD2 para adaptadores ELM327 (Bluetooth, USB ou Wi-Fi).

Exemplos:
  python obd_scan.py --port COM5 info        # tensao, protocolo, VIN, status da luz de injecao
  python obd_scan.py --port COM5 dtc         # codigos de falha (gravados, pendentes, permanentes)
  python obd_scan.py --port COM5 freeze      # "foto" dos sensores no momento da falha
  python obd_scan.py --port COM5 live --csv log.csv   # sensores ao vivo + gravacao
  python obd_scan.py --port COM5 partida     # grava rpm/tensao durante a partida (carro que nao pega)
  python obd_scan.py --port COM5 renault     # sinais Renault Duster (sincronismo, bomba, etc.)
  python obd_scan.py --port COM5 modules     # procura outros modulos (ABS, airbag, cambio...)
  python obd_scan.py --port COM5 raw         # comandos livres (AT, modo 21/22...)

--port aceita: COM5 (Windows), /dev/rfcomm0 (Linux), /dev/tty.OBDII (Mac)
ou socket://192.168.0.10:35000 (ELM327 Wi-Fi / simulador).
"""
import argparse
import csv
import datetime as dt
import sys
import time

try:
    import serial
except ImportError:
    sys.exit("Falta o pyserial. Instale com:  pip install pyserial")


# ----------------------------------------------------------------------------
# Comunicacao com o ELM327
# ----------------------------------------------------------------------------
ELM_ERRORS = ("NO DATA", "UNABLE TO CONNECT", "CAN ERROR", "BUS ERROR", "BUS BUSY",
              "STOPPED", "ERROR", "?", "FB ERROR", "DATA ERROR", "BUFFER FULL", "<RX ERROR")


class ELM327:
    def __init__(self, port, baud=38400, timeout=5.0, verbose=False):
        self.verbose = verbose
        self.ser = serial.serial_for_url(port, baudrate=baud, timeout=0.1)
        self.timeout = timeout
        self.protocol = None      # numero do protocolo (ATDPN)
        self.is_can = False

    def close(self):
        try:
            self.ser.close()
        except Exception:
            pass

    def send(self, cmd, timeout=None):
        """Envia um comando e devolve as linhas de resposta (sem o prompt '>')."""
        timeout = timeout or self.timeout
        self.ser.reset_input_buffer()
        self.ser.write((cmd + "\r").encode("ascii"))
        buf = b""
        end = time.time() + timeout
        while time.time() < end:
            chunk = self.ser.read(256)
            if chunk:
                buf += chunk
                if b">" in buf:
                    break
        text = buf.decode("ascii", errors="ignore").replace(">", "")
        lines = [l.strip() for l in text.replace("\r", "\n").split("\n")]
        lines = [l for l in lines if l and l != cmd and not l.startswith("SEARCHING")
                 and not l.startswith("BUS INIT")]
        if self.verbose:
            print(f"  >> {cmd}  <<  {lines}")
        return lines

    def init(self):
        self.send("ATZ", timeout=3)          # reset
        time.sleep(0.5)
        for c in ("ATE0", "ATL0", "ATS1", "ATH1", "ATAT1", "ATSP0"):
            self.send(c)
        version = " ".join(self.send("ATI"))
        # forca a deteccao do protocolo com um pedido simples
        r = self.send("0100", timeout=10)
        dpn = "".join(self.send("ATDPN")).upper().lstrip("A")
        self.protocol = dpn
        self.is_can = dpn in ("6", "7", "8", "9", "A", "B", "C")
        return version, r

    def protocol_name(self):
        return " ".join(self.send("ATDP"))

    def battery_voltage(self):
        r = self.send("ATRV")
        if r:
            try:
                return float(r[0].upper().replace("V", ""))
            except ValueError:
                pass
        return None

    # -- parser de respostas ------------------------------------------------
    def parse(self, lines):
        """Agrupa os bytes de dados por modulo (ECU). Devolve {ecu: [bytes]}."""
        out = {}
        frames = {}
        for line in lines:
            up = line.upper()
            if any(up.startswith(e) for e in ELM_ERRORS):
                continue
            toks = up.split()
            if not toks:
                continue
            try:
                if self.is_can:
                    if len(toks[0]) == 3:            # CAN 11 bits: "7E8 06 41 00 ..."
                        ecu, data = toks[0], [int(t, 16) for t in toks[1:]]
                    else:                             # CAN 29 bits: "18 DA F1 10 ..."
                        ecu = "".join(toks[:4])
                        data = [int(t, 16) for t in toks[4:]]
                    frames.setdefault(ecu, []).append(data)
                else:                                 # ISO9141/KWP/J1850: 3 bytes header + dados + checksum
                    b = [int(t, 16) for t in toks]
                    ecu = f"{b[2]:02X}"
                    out.setdefault(ecu, []).extend(b[3:-1])
            except ValueError:
                continue
        # remontagem ISO-TP (mensagens com varios quadros)
        for ecu, fl in frames.items():
            payload, length = [], None
            for f in fl:
                if not f:
                    continue
                kind = f[0] >> 4
                if kind == 0:                         # quadro unico
                    length = f[0] & 0x0F
                    payload = f[1:1 + length]
                elif kind == 1:                       # primeiro quadro
                    length = ((f[0] & 0x0F) << 8) | f[1]
                    payload = f[2:]
                elif kind == 2:                       # quadro consecutivo
                    payload += f[1:]
            if length is not None:
                payload = payload[:length]
            out[ecu] = payload
        return out

    def query(self, cmd, timeout=None):
        return self.parse(self.send(cmd, timeout))


# ----------------------------------------------------------------------------
# Decodificacao dos PIDs padrao (modo 01 / 02)
# ----------------------------------------------------------------------------
def _u16(d):
    return d[0] * 256 + d[1]


PIDS = {
    # pid: (nome, unidade, nbytes, funcao)
    0x04: ("Carga do motor", "%", 1, lambda d: d[0] * 100 / 255),
    0x05: ("Temp. liquido arrefecimento", "C", 1, lambda d: d[0] - 40),
    0x06: ("Correcao combustivel curta B1", "%", 1, lambda d: d[0] * 100 / 128 - 100),
    0x07: ("Correcao combustivel longa B1", "%", 1, lambda d: d[0] * 100 / 128 - 100),
    0x08: ("Correcao combustivel curta B2", "%", 1, lambda d: d[0] * 100 / 128 - 100),
    0x09: ("Correcao combustivel longa B2", "%", 1, lambda d: d[0] * 100 / 128 - 100),
    0x0A: ("Pressao combustivel", "kPa", 1, lambda d: d[0] * 3),
    0x0B: ("Pressao coletor (MAP)", "kPa", 1, lambda d: d[0]),
    0x0C: ("Rotacao", "rpm", 2, lambda d: _u16(d) / 4),
    0x0D: ("Velocidade", "km/h", 1, lambda d: d[0]),
    0x0E: ("Avanco de ignicao", "graus", 1, lambda d: d[0] / 2 - 64),
    0x0F: ("Temp. ar admissao", "C", 1, lambda d: d[0] - 40),
    0x10: ("Fluxo de ar (MAF)", "g/s", 2, lambda d: _u16(d) / 100),
    0x11: ("Posicao borboleta", "%", 1, lambda d: d[0] * 100 / 255),
    0x1F: ("Tempo desde partida", "s", 2, lambda d: _u16(d)),
    0x21: ("Distancia com luz acesa", "km", 2, lambda d: _u16(d)),
    0x22: ("Pressao flauta (rel.)", "kPa", 2, lambda d: _u16(d) * 0.079),
    0x23: ("Pressao flauta", "kPa", 2, lambda d: _u16(d) * 10),
    0x2C: ("EGR comandado", "%", 1, lambda d: d[0] * 100 / 255),
    0x2D: ("Erro EGR", "%", 1, lambda d: d[0] * 100 / 128 - 100),
    0x2E: ("Purga canister comandada", "%", 1, lambda d: d[0] * 100 / 255),
    0x2F: ("Nivel de combustivel", "%", 1, lambda d: d[0] * 100 / 255),
    0x30: ("Aquecimentos desde apagar codigos", "", 1, lambda d: d[0]),
    0x31: ("Distancia desde apagar codigos", "km", 2, lambda d: _u16(d)),
    0x33: ("Pressao barometrica", "kPa", 1, lambda d: d[0]),
    0x3C: ("Temp. catalisador B1S1", "C", 2, lambda d: _u16(d) / 10 - 40),
    0x3D: ("Temp. catalisador B2S1", "C", 2, lambda d: _u16(d) / 10 - 40),
    0x42: ("Tensao do modulo (ECU)", "V", 2, lambda d: _u16(d) / 1000),
    0x43: ("Carga absoluta", "%", 2, lambda d: _u16(d) * 100 / 255),
    0x44: ("Lambda comandado", "", 2, lambda d: _u16(d) * 2 / 65536),
    0x45: ("Borboleta relativa", "%", 1, lambda d: d[0] * 100 / 255),
    0x46: ("Temp. ambiente", "C", 1, lambda d: d[0] - 40),
    0x47: ("Borboleta B", "%", 1, lambda d: d[0] * 100 / 255),
    0x49: ("Pedal acelerador D", "%", 1, lambda d: d[0] * 100 / 255),
    0x4A: ("Pedal acelerador E", "%", 1, lambda d: d[0] * 100 / 255),
    0x4C: ("Atuador borboleta comandado", "%", 1, lambda d: d[0] * 100 / 255),
    0x52: ("Percentual de etanol", "%", 1, lambda d: d[0] * 100 / 255),
    0x5C: ("Temp. oleo", "C", 1, lambda d: d[0] - 40),
    0x5E: ("Consumo combustivel", "L/h", 2, lambda d: _u16(d) / 20),
}
# sondas lambda convencionais: tensao (0 a 1,275 V) + correcao
for i, pid in enumerate(range(0x14, 0x1C)):
    b, s = i // 4 + 1, i % 4 + 1
    PIDS[pid] = (f"Sonda lambda B{b}S{s} tensao", "V", 2, lambda d: d[0] / 200)
# sondas lambda banda larga (tensao)
for i, pid in enumerate(range(0x24, 0x2C)):
    PIDS[pid] = (f"Sonda banda larga {i + 1} tensao", "V", 4, lambda d: _u16(d[2:4]) * 8 / 65536)

FUEL_SYS = {1: "malha aberta (frio)", 2: "malha fechada (usando sonda)", 4: "malha aberta (carga/corte)",
            8: "malha aberta (falha no sistema)", 16: "malha fechada (falha na sonda)"}


def decode_pid(pid, data):
    if pid in PIDS:
        name, unit, n, fn = PIDS[pid]
        if len(data) >= n:
            return name, round(fn(data[:n]), 3), unit
    if pid == 0x03 and data:
        return "Sistema de combustivel", FUEL_SYS.get(data[0], hex(data[0])), ""
    if pid == 0x01 and len(data) >= 4:
        mil = "ACESA" if data[0] & 0x80 else "apagada"
        return "Luz de injecao / n. de codigos", f"{mil}, {data[0] & 0x7F} codigo(s)", ""
    return None


# ----------------------------------------------------------------------------
# Funcoes de alto nivel
# ----------------------------------------------------------------------------
def first_ecu(resp, mode_byte):
    """Devolve (ecu, dados) da primeira resposta valida; prefere o motor (7E8)."""
    items = sorted(resp.items(), key=lambda kv: (kv[0] != "7E8", kv[0]))
    for ecu, data in items:
        if data and data[0] == mode_byte:
            return ecu, data
    return None, None


def supported_pids(elm, mode=1):
    pids = set()
    base = 0
    while True:
        cmd = f"{mode:02X}{base:02X}" + ("00" if mode == 2 else "")
        _, data = first_ecu(elm.query(cmd), 0x40 + mode)
        if not data:
            break
        bits = data[2:6] if mode == 1 else data[3:7]
        if len(bits) < 4:
            break
        mask = int.from_bytes(bytes(bits), "big")
        for i in range(32):
            if mask & (1 << (31 - i)):
                pids.add(base + i + 1)
        if base + 0x20 not in pids or base >= 0xC0:
            break
        base += 0x20
    return sorted(p for p in pids if p % 0x20 != 0)


def read_pid(elm, pid, mode=1):
    cmd = f"{mode:02X}{pid:02X}" + ("00" if mode == 2 else "")
    _, data = first_ecu(elm.query(cmd), 0x40 + mode)
    if not data:
        return None
    payload = data[2:] if mode == 1 else data[3:]
    return decode_pid(pid, payload)


def dtc_to_str(b1, b2):
    letter = "PCBU"[b1 >> 6]
    return f"{letter}{(b1 >> 4) & 3}{b1 & 0x0F:X}{b2:02X}"


def read_dtcs(elm, mode):
    resp = elm.query(f"{mode:02X}")
    result = {}
    for ecu, data in resp.items():
        if not data or data[0] != 0x40 + mode:
            continue
        body = data[2:] if elm.is_can else data[1:]   # no CAN vem um byte com a quantidade
        codes = []
        for i in range(0, len(body) - 1, 2):
            if body[i] == 0 and body[i + 1] == 0:
                continue
            codes.append(dtc_to_str(body[i], body[i + 1]))
        result[ecu] = codes
    return result


def read_vin(elm):
    _, data = first_ecu(elm.query("0902", timeout=5), 0x49)
    if not data:
        return None
    chars = bytes(b for b in data[3:] if 32 < b < 127).decode("ascii", "ignore")
    return chars[-17:] if len(chars) >= 17 else chars or None


# ----------------------------------------------------------------------------
# Comandos
# ----------------------------------------------------------------------------
def cmd_info(elm, args):
    print(f"Protocolo:        {elm.protocol_name()}")
    v = elm.battery_voltage()
    print(f"Tensao bateria:   {v} V  (medida no pino 16 pelo ELM327)")
    if v is not None:
        if v < 12.2:
            print("                  -> baixa com motor desligado (bateria fraca/descarregada?)")
        elif v > 14.8:
            print("                  -> alta: verificar regulador do alternador")
    print(f"VIN (chassi):     {read_vin(elm) or 'nao informado'}")
    st = read_pid(elm, 0x01)
    if st:
        print(f"{st[0]}: {st[1]}")
    fs = read_pid(elm, 0x03)
    if fs:
        print(f"{fs[0]}: {fs[1]}")
    pids = supported_pids(elm)
    print(f"\nPIDs suportados pela ECU do motor ({len(pids)}):")
    for p in pids:
        name = PIDS.get(p, ("(sem decodificacao)",))[0]
        print(f"  01{p:02X}  {name}")


def cmd_dtc(elm, args):
    for mode, label in ((3, "GRAVADOS (confirmados)"), (7, "PENDENTES (falha detectada, ainda nao confirmada)"),
                        (0x0A, "PERMANENTES")):
        res = read_dtcs(elm, mode)
        print(f"\nCodigos {label}:")
        if not res:
            print("  (sem resposta / nao suportado)")
        for ecu, codes in res.items():
            print(f"  modulo {ecu}: {', '.join(codes) if codes else 'nenhum'}")


def cmd_freeze(elm, args):
    _, data = first_ecu(elm.query("020200"), 0x42)
    if not data or len(data) < 5 or (data[3] == 0 and data[4] == 0):
        print("Nenhum freeze frame gravado.")
        return
    print(f"Freeze frame gerado pelo codigo {dtc_to_str(data[3], data[4])}:")
    for p in supported_pids(elm, mode=2):
        r = read_pid(elm, p, mode=2)
        if r:
            print(f"  {r[0]:<36} {r[1]} {r[2]}")


def cmd_live(elm, args):
    if args.pids:
        pids = [int(p, 16) for p in args.pids.split(",")]
    else:
        pids = [p for p in supported_pids(elm) if p in PIDS or p == 0x03]
    print(f"Lendo {len(pids)} sensores. Ctrl+C para parar.")
    writer, fh = None, None
    if args.csv:
        fh = open(args.csv, "w", newline="", encoding="utf-8")
        writer = csv.writer(fh, delimiter=";")
        header = ["hora", "bateria_V"] + [f"{PIDS.get(p, (f'01{p:02X}',))[0]}" for p in pids]
        writer.writerow(header)
    try:
        while True:
            t0 = time.time()
            vbat = elm.battery_voltage()
            row = [dt.datetime.now().strftime("%H:%M:%S.%f")[:-3], vbat]
            lines = [f"{'Tensao bateria (ATRV)':<36} {vbat} V"]
            for p in pids:
                r = read_pid(elm, p)
                row.append(r[1] if r else "")
                if r:
                    lines.append(f"{r[0]:<36} {r[1]} {r[2]}")
            if writer:
                writer.writerow(row)
                fh.flush()
            print("\033[2J\033[H" + f"car_scan - ao vivo ({time.time() - t0:.1f}s por ciclo)\n")
            print("\n".join(lines))
            time.sleep(max(0, args.interval - (time.time() - t0)))
    except KeyboardInterrupt:
        pass
    finally:
        if fh:
            fh.close()
            print(f"\nGravado em {args.csv}")


def cmd_crank(elm, args):
    """Grava RPM, tensao e temperaturas o mais rapido possivel durante a partida."""
    pids = [0x0C, 0x05, 0x0F, 0x11]
    fname = args.csv or f"partida_{dt.datetime.now():%Y%m%d_%H%M%S}.csv"
    print("Modo PARTIDA: com a chave ligada (motor parado), de a partida agora.")
    print(f"Gravando em {fname}. Ctrl+C para parar.\n")
    print(f"{'hora':<13}{'bateria V':>10}{'rpm':>8}{'agua C':>8}{'ar C':>7}{'borb %':>8}")
    max_rpm, min_v, n = 0, 99.0, 0
    with open(fname, "w", newline="", encoding="utf-8") as fh:
        w = csv.writer(fh, delimiter=";")
        w.writerow(["hora", "bateria_V", "rpm", "temp_agua_C", "temp_ar_C", "borboleta_pct"])
        try:
            while True:
                v = elm.battery_voltage()
                vals = []
                for p in pids:
                    r = read_pid(elm, p)
                    vals.append(r[1] if r else "")
                t = dt.datetime.now().strftime("%H:%M:%S.%f")[:-3]
                w.writerow([t, v] + vals)
                fh.flush()
                n += 1
                if v:
                    min_v = min(min_v, v)
                if isinstance(vals[0], (int, float)):
                    max_rpm = max(max_rpm, vals[0])
                print(f"{t:<13}{v or '':>10}" + "".join(f"{str(x):>8}" for x in vals))
        except KeyboardInterrupt:
            pass
    print(f"\nResumo: {n} leituras, tensao minima {min_v} V, rpm maximo {max_rpm}.")
    if max_rpm == 0:
        print("RPM ficou em 0: a central NAO viu o motor girar -> suspeita do sensor de rotacao (CKP).")
    elif max_rpm < 400:
        print("RPM de partida presente e o motor nao pegou -> sensor de rotacao OK; suspeitar de combustivel/ignicao.")
    if min_v < 9.6:
        print("Tensao caiu abaixo de 9,6 V na partida: bateria/cabos fracos podem atrapalhar.")


def _load_renault():
    import json, os
    path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "renault_duster_pids.json")
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def _rdecode(sig, data):
    bix, ln = sig["bix"], sig["len"]
    if (bix + ln + 7) // 8 > len(data):
        return None
    raw = 0
    for i in range(ln):
        b = bix + i
        raw = (raw << 1) | ((data[b // 8] >> (7 - b % 8)) & 1)
    if sig["sign"] and raw & (1 << (ln - 1)):
        raw -= 1 << ln
    return round(raw * sig["mul"] / sig["div"] + sig["add"], 3)


def cmd_renault(elm, args):
    """Sinais especificos da injecao Renault Duster (OBDb, CC BY-SA 4.0)."""
    db = _load_renault()
    print(f"Fonte: {db['source']}")
    elm.send(f"ATSH{db['header']}")
    elm.send(f"ATCRA{db['rx']}")
    by_did = {}
    for s in db["signals"]:
        by_did.setdefault(s["did"], []).append(s)
    for did, sigs in by_did.items():
        d = elm.query(f"22{did}", timeout=1.5).get(db["rx"])
        if not d or len(d) < 4 or d[0] != 0x62 or f"{d[1]:02X}{d[2]:02X}" != did:
            continue
        for s in sigs:
            print(f"  22{did}  {s['name']:<50} {_rdecode(s, d[3:])} {s['unit']}")
    elm.send("ATAR")
    elm.send("ATSH7DF")


# Enderecos CAN conhecidos de modulos Renault/Dacia (pedido -> resposta)
RENAULT_MODULES = {
    "7E0": ("7E8", "Injecao (motor)"), "7E1": ("7E9", "Cambio automatico"),
    "740": ("760", "ABS/ESP"), "742": ("762", "Direcao eletrica"),
    "743": ("763", "Painel de instrumentos"), "744": ("764", "Ar-condicionado"),
    "745": ("765", "UCH (carroceria)"), "752": ("772", "Airbag"),
    "74D": ("76D", "Ajuda ao estacionamento"), "7DA": ("7DA", "Diagnostico/gateway"),
}


def _try_module(elm, tx, rx):
    elm.send(f"ATSH{tx}")
    elm.send(f"ATCRA{rx}")
    for req, ok in (("3E00", 0x7E), ("1081", 0x50), ("10C0", 0x50)):
        resp = elm.query(req, timeout=1)
        for ecu, data in resp.items():
            if data and data[0] in (ok, 0x7F):
                return True
    return False


def _module_dtcs(elm):
    """Tenta ler falhas pelos servicos KWP2000 (17/18) e UDS (19)."""
    for req, pos in (("1902FF", 0x59), ("1902AF", 0x59), ("17FF00", 0x57), ("1800FF00", 0x58)):
        resp = elm.query(req, timeout=2)
        for ecu, data in resp.items():
            if not data or data[0] != pos:
                continue
            codes = []
            if pos == 0x59:                           # UDS: 59 02 mascara [3 bytes DTC + status]...
                body = data[3:]
                for i in range(0, len(body) - 3, 4):
                    codes.append(f"{dtc_to_str(body[i], body[i + 1])}-{body[i + 2]:02X} (status {body[i + 3]:02X})")
            else:                                     # KWP: 57/58 n [2 bytes DTC + status]...
                body = data[2:]
                for i in range(0, len(body) - 2, 3):
                    codes.append(f"{dtc_to_str(body[i], body[i + 1])} (status {body[i + 2]:02X})")
            return req, codes
    return None, None


def cmd_modules(elm, args):
    if not elm.is_can:
        print("A varredura de modulos so funciona em carros com rede CAN.")
        return
    print("Procurando modulos (enderecos conhecidos Renault/Dacia + padrao OBD)...")
    found = []
    for tx, (rx, name) in RENAULT_MODULES.items():
        ok = _try_module(elm, tx, rx)
        print(f"  {tx}->{rx}  {name:<26} {'RESPONDEU' if ok else '-'}")
        if ok:
            found.append((tx, rx, name))
    if args.full:
        print("Varredura completa 700-7F7 (demora alguns minutos)...")
        known = set(RENAULT_MODULES)
        for tx in range(0x700, 0x7F8):
            txs = f"{tx:03X}"
            if txs in known:
                continue
            elm.send(f"ATSH{txs}")
            elm.send("ATAR")
            resp = elm.query("3E00", timeout=0.5)
            for ecu, data in resp.items():
                if data and data[0] in (0x7E, 0x7F):
                    print(f"  {txs}->{ecu}  responde")
                    found.append((txs, ecu, "desconhecido"))
    print("\nFalhas por modulo:")
    for tx, rx, name in found:
        elm.send(f"ATSH{tx}")
        elm.send(f"ATCRA{rx}")
        req, codes = _module_dtcs(elm)
        if req is None:
            print(f"  {name}: nao respondeu aos pedidos de falhas")
        else:
            print(f"  {name} (servico {req[:2]}): {', '.join(codes) if codes else 'nenhuma falha'}")
    elm.send("ATAR")
    elm.send("ATSH7DF")


def cmd_raw(elm, args):
    print("Modo livre: digite comandos (ex.: ATRV, 0105, ATSH7E0, 2101, 22F190). 'sair' para terminar.")
    while True:
        try:
            c = input("elm> ").strip()
        except (EOFError, KeyboardInterrupt):
            break
        if c.lower() in ("sair", "exit", "quit"):
            break
        if c:
            lines = elm.send(c.replace(" ", "").upper())
            print("\n".join(lines))
            parsed = elm.parse(lines)
            for ecu, data in parsed.items():
                print(f"  [{ecu}] {' '.join(f'{b:02X}' for b in data)}")


def cmd_clear(elm, args):
    print("ATENCAO: apagar os codigos tambem apaga o freeze frame e os testes de prontidao.")
    print("Anote os codigos antes (comando 'dtc' e 'freeze').")
    if input("Digite APAGAR para confirmar: ").strip() != "APAGAR":
        print("Cancelado.")
        return
    print(elm.send("04"))


def main():
    ap = argparse.ArgumentParser(description="Leitor OBD2 para ELM327")
    ap.add_argument("--port", required=True, help="COM5, /dev/rfcomm0 ou socket://host:porta")
    ap.add_argument("--baud", type=int, default=38400)
    ap.add_argument("-v", "--verbose", action="store_true", help="mostra os comandos trocados com o ELM327")
    sub = ap.add_subparsers(dest="cmd", required=True)
    sub.add_parser("info")
    sub.add_parser("dtc")
    sub.add_parser("freeze")
    lv = sub.add_parser("live")
    lv.add_argument("--pids", help="lista de PIDs em hexa, ex.: 0C,0D,05,42,14")
    lv.add_argument("--csv", help="grava as leituras neste arquivo")
    lv.add_argument("--interval", type=float, default=0.5)
    md = sub.add_parser("modules")
    md.add_argument("--full", action="store_true", help="varre todos os enderecos 700-7F7")
    cr = sub.add_parser("partida", help="grava rpm/tensao/temperaturas durante a partida")
    cr.add_argument("--csv")
    sub.add_parser("renault", help="sinais especificos da injecao Renault Duster (OBDb)")
    sub.add_parser("raw")
    sub.add_parser("clear")
    args = ap.parse_args()

    elm = ELM327(args.port, args.baud, verbose=args.verbose)
    try:
        version, first = elm.init()
        print(f"Adaptador: {version}")
        if not elm.parse(first):
            print(f"Aviso: o carro nao respondeu ao pedido inicial ({' '.join(first)}). Ignicao ligada?")
        {"info": cmd_info, "dtc": cmd_dtc, "freeze": cmd_freeze, "live": cmd_live,
         "modules": cmd_modules, "partida": cmd_crank, "renault": cmd_renault, "raw": cmd_raw, "clear": cmd_clear}[args.cmd](elm, args)
    finally:
        elm.close()


if __name__ == "__main__":
    main()
