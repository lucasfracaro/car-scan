package br.carscan

import java.util.Locale

/** PIDs padrao OBD2 (modo 01/02), funcoes de falhas e modulos. */
data class Pid(val name: String, val unit: String, val bytes: Int, val fn: (List<Int>) -> Any)

data class Reading(val name: String, val value: Any, val unit: String)

/** Leitura de um PID com o status da consulta. [reading] so existe quando status == OK. */
data class PidResult(val query: QueryResult, val reading: Reading?) {
    val status: QueryStatus get() = query.status
}

/** Leitura de um DID Renault com o status da consulta e o status de cada sinal. */
data class DidResult(val did: String, val query: QueryResult, val values: Map<RSig, Double>) {
    val status: QueryStatus get() = query.status
    /** Status individual: um sinal que nao coube no payload vira PARSE_ERROR, os demais ficam OK. */
    fun statusOf(sig: RSig): QueryStatus = when {
        status != QueryStatus.OK -> status
        sig in values -> QueryStatus.OK
        else -> QueryStatus.PARSE_ERROR
    }
}

object Obd {
    private fun u16(d: List<Int>) = d[0] * 256 + d[1]
    private fun pct(d: List<Int>) = d[0] * 100.0 / 255
    private fun trim(d: List<Int>) = d[0] * 100.0 / 128 - 100

    val PIDS: Map<Int, Pid> = buildMap {
        put(0x04, Pid("Carga do motor", "%", 1, ::pct))
        put(0x05, Pid("Temp. agua (motor)", "°C", 1) { it[0] - 40 })
        put(0x06, Pid("Correcao comb. curta", "%", 1, ::trim))
        put(0x07, Pid("Correcao comb. longa", "%", 1, ::trim))
        put(0x0A, Pid("Pressao combustivel", "kPa", 1) { it[0] * 3 })
        put(0x0B, Pid("Pressao coletor (MAP)", "kPa", 1) { it[0] })
        put(0x0C, Pid("Rotacao", "rpm", 2) { u16(it) / 4.0 })
        put(0x0D, Pid("Velocidade", "km/h", 1) { it[0] })
        put(0x0E, Pid("Avanco ignicao", "°", 1) { it[0] / 2.0 - 64 })
        put(0x0F, Pid("Temp. ar admissao", "°C", 1) { it[0] - 40 })
        put(0x10, Pid("Fluxo de ar (MAF)", "g/s", 2) { u16(it) / 100.0 })
        put(0x11, Pid("Borboleta", "%", 1, ::pct))
        put(0x1F, Pid("Tempo desde partida", "s", 2) { u16(it) })
        put(0x21, Pid("Distancia luz acesa", "km", 2) { u16(it) })
        put(0x23, Pid("Pressao flauta", "kPa", 2) { u16(it) * 10 })
        put(0x2E, Pid("Purga canister", "%", 1, ::pct))
        put(0x2F, Pid("Nivel combustivel", "%", 1, ::pct))
        put(0x31, Pid("Km desde apagar codigos", "km", 2) { u16(it) })
        put(0x33, Pid("Pressao barometrica", "kPa", 1) { it[0] })
        put(0x3C, Pid("Temp. catalisador", "°C", 2) { u16(it) / 10.0 - 40 })
        put(0x42, Pid("Tensao da ECU", "V", 2) { u16(it) / 1000.0 })
        put(0x43, Pid("Carga absoluta", "%", 2) { u16(it) * 100.0 / 255 })
        put(0x44, Pid("Lambda comandado", "", 2) { u16(it) * 2.0 / 65536 })
        put(0x45, Pid("Borboleta relativa", "%", 1, ::pct))
        put(0x46, Pid("Temp. ambiente", "°C", 1) { it[0] - 40 })
        put(0x47, Pid("Borboleta B", "%", 1, ::pct))
        put(0x49, Pid("Pedal acelerador D", "%", 1, ::pct))
        put(0x4A, Pid("Pedal acelerador E", "%", 1, ::pct))
        put(0x4C, Pid("Borboleta comandada", "%", 1, ::pct))
        put(0x52, Pid("Etanol no tanque", "%", 1, ::pct))
        put(0x5C, Pid("Temp. oleo", "°C", 1) { it[0] - 40 })
        put(0x5E, Pid("Consumo", "L/h", 2) { u16(it) / 20.0 })
        for ((i, pid) in (0x14..0x1B).withIndex()) {
            put(pid, Pid("Sonda lambda B${i / 4 + 1}S${i % 4 + 1}", "V", 2) { it[0] / 200.0 })
        }
        for ((i, pid) in (0x24..0x2B).withIndex()) {
            put(pid, Pid("Sonda banda larga ${i + 1}", "V", 4) { u16(it.subList(2, 4)) * 8.0 / 65536 })
        }
    }

    private val fuelSys = mapOf(
        1 to "malha aberta (frio)", 2 to "malha fechada (sonda)", 4 to "malha aberta (carga)",
        8 to "malha aberta (FALHA)", 16 to "malha fechada (falha sonda)"
    )

    fun fmt(v: Any): String = when (v) {
        is Double -> if (v == Math.floor(v) && Math.abs(v) < 1e6) v.toLong().toString() else String.format(Locale.US, "%.2f", v)
        else -> v.toString()
    }

    fun decode(pid: Int, data: List<Int>): Reading? {
        PIDS[pid]?.let { p -> if (data.size >= p.bytes) return Reading(p.name, p.fn(data.take(p.bytes)), p.unit) }
        if (pid == 0x03 && data.isNotEmpty()) return Reading("Sistema combustivel", fuelSys[data[0]] ?: "0x%02X".format(data[0]), "")
        if (pid == 0x01 && data.size >= 4) {
            val mil = if (data[0] and 0x80 != 0) "ACESA" else "apagada"
            return Reading("Luz injecao", "$mil, ${data[0] and 0x7F} codigo(s)", "")
        }
        return null
    }

    fun firstEcu(resp: Map<String, List<Int>>, modeByte: Int): List<Int>? =
        resp.entries.sortedBy { if (it.key == "7E8") "" else it.key }
            .firstOrNull { it.value.isNotEmpty() && it.value[0] == modeByte }?.value

    /**
     * PIDs anunciados pelos bitmaps. [deadline] (nanoTime) interrompe a busca se o prazo acabar; cada pedido usa
     * o menor entre [timeoutMs] e o tempo que resta. So aceita bitmap de resposta completa (com prompt) e com eco.
     */
    fun supportedPids(elm: Elm327, mode: Int = 1, timeoutMs: Long = 5000, deadline: Long? = null,
                      nanoTime: () -> Long = System::nanoTime): List<Int> {
        val pids = sortedSetOf<Int>()
        var base = 0
        while (true) {
            val t = if (deadline != null) minOf(timeoutMs, (deadline - nanoTime()) / 1_000_000) else timeoutMs
            if (t <= 0) break
            val cmd = "%02X%02X".format(mode, base) + if (mode == 2) "00" else ""
            val q = elm.request(cmd, t)
            if (q.status == QueryStatus.TRANSPORT_ERROR) throw java.io.IOException(q.error ?: "Bluetooth")
            if (!q.ok) break
            val data = firstEcu(q.responses, 0x40 + mode)
                ?.takeIf { it.size >= 2 && it[1] == base && (mode == 1 || (it.size >= 3 && it[2] == 0)) } ?: break
            val bits = if (mode == 1) data.drop(2).take(4) else data.drop(3).take(4)
            if (bits.size < 4) break
            val mask = (bits[0].toLong() shl 24) or (bits[1].toLong() shl 16) or (bits[2].toLong() shl 8) or bits[3].toLong()
            for (i in 0 until 32) if (mask and (1L shl (31 - i)) != 0L) pids.add(base + i + 1)
            if ((base + 0x20) !in pids || base >= 0xC0) break
            base += 0x20
        }
        return pids.filter { it % 0x20 != 0 }
    }

    fun readPid(elm: Elm327, pid: Int, mode: Int = 1): Reading? = queryPid(elm, pid, mode).reading

    /** Le um PID devolvendo tambem o motivo quando nao ha valor (NO DATA, timeout, NRC...). */
    fun queryPid(elm: Elm327, pid: Int, mode: Int = 1, timeoutMs: Long = 5000, expectedRx: String? = null): PidResult {
        val cmd = "%02X%02X".format(mode, pid) + if (mode == 2) "00" else ""
        val q = elm.request(cmd, timeoutMs, expectedRx, frames = if (mode == 1 && elm.speed.countHint) 1 else null)
        if (!q.ok) return PidResult(q, null)
        val data = (if (expectedRx != null) q.responses.filterKeys { it == expectedRx } else q.responses)
            .let { firstEcu(it, 0x40 + mode) }
            ?: return PidResult(q.withStatus(QueryStatus.UNEXPECTED_RESPONSE, q.raw), null)
        // a resposta tem de ecoar o PID pedido (e o quadro 00 no modo 02); senao e de outra consulta
        if (data.size < 2 || data[1] != pid || (mode == 2 && (data.size < 3 || data[2] != 0)))
            return PidResult(q.withStatus(QueryStatus.UNEXPECTED_RESPONSE, q.raw), null)
        val r = decode(pid, if (mode == 1) data.drop(2) else data.drop(3))
            ?: return PidResult(q.withStatus(QueryStatus.PARSE_ERROR, "resposta curta: ${q.raw}"), null)
        return PidResult(q, r)
    }

    fun dtcToStr(b1: Int, b2: Int) = "${"PCBU"[b1 shr 6]}${(b1 shr 4) and 3}%X%02X".format(b1 and 0x0F, b2)

    fun readDtcs(elm: Elm327, mode: Int): Map<String, List<String>> {
        val res = LinkedHashMap<String, List<String>>()
        for ((ecu, data) in elm.query("%02X".format(mode))) {
            if (data.isEmpty() || data[0] != 0x40 + mode) continue
            val body = if (elm.isCan) data.drop(2) else data.drop(1)
            val codes = mutableListOf<String>()
            var i = 0
            while (i + 1 < body.size) {
                if (body[i] != 0 || body[i + 1] != 0) codes.add(dtcToStr(body[i], body[i + 1]))
                i += 2
            }
            res[ecu] = codes
        }
        return res
    }

    /** Leitura de falhas de um modo (03, 07, 0A), do status 0101 ou do freeze frame 0202, por modulo, com o motivo quando nao houver. */
    data class DtcRead(val mode: String, val ecu: String, val status: QueryStatus, val codes: List<String>, val raw: String, val error: String?)

    /** Pedidos da foto de falhas: so leitura. O modo 04 (apagar) nunca esta aqui. */
    val DTC_MODES = listOf("03", "07", "0A", "0101", "0202")

    private fun dtcCommand(mode: String) = if (mode == "0202") "020200" else mode

    /**
     * Le um item da foto de falhas, validando prompt, servico, eco do PID e a contagem de codigos.
     * Resposta incompleta ou inconsistente nunca vira "nenhuma falha": fica com o status e o texto bruto.
     */
    fun dtcRead(elm: Elm327, mode: String, timeoutMs: Long = 1500): List<DtcRead> {
        val q = elm.request(dtcCommand(mode), timeoutMs)
        if (q.status == QueryStatus.TRANSPORT_ERROR) throw java.io.IOException(q.error ?: "Bluetooth")
        if (!q.ok) return listOf(DtcRead(mode, "", q.status, emptyList(), q.raw, q.error))
        val sid = mode.take(2).toInt(16) + 0x40
        val out = mutableListOf<DtcRead>()
        for ((ecu, data) in q.responses) {
            if (data.isEmpty() || data[0] != sid) continue
            fun bad(why: String) = DtcRead(mode, ecu, QueryStatus.PARSE_ERROR, emptyList(), q.raw, why)
            out.add(when (mode) {
                "0101" -> if (data.size < 6 || data[1] != 0x01) bad("resposta curta ou de outro PID")
                    else DtcRead(mode, ecu, QueryStatus.OK,
                        listOf("MIL ${if (data[2] and 0x80 != 0) "acesa" else "apagada"}, ${data[2] and 0x7F} código(s)"), q.raw, null)
                "0202" -> if (data.size < 5 || data[1] != 0x02 || data[2] != 0x00) bad("resposta curta ou de outro PID")
                    else DtcRead(mode, ecu, QueryStatus.OK,
                        if (data[3] == 0 && data[4] == 0) emptyList() else listOf("freeze frame: ${dtcToStr(data[3], data[4])}"), q.raw, null)
                else -> {
                    val codes = mutableListOf<String>()
                    if (elm.isCan) {
                        val count = data.getOrNull(1)
                        val body = data.drop(2)
                        if (count == null || body.size < count * 2) bad("contagem de códigos ($count) maior que os bytes recebidos")
                        else {
                            for (i in 0 until count) if (body[2 * i] != 0 || body[2 * i + 1] != 0) codes.add(dtcToStr(body[2 * i], body[2 * i + 1]))
                            DtcRead(mode, ecu, QueryStatus.OK, codes, q.raw, null)
                        }
                    } else {
                        val body = data.drop(1)
                        var i = 0
                        while (i + 1 < body.size) { if (body[i] != 0 || body[i + 1] != 0) codes.add(dtcToStr(body[i], body[i + 1])); i += 2 }
                        DtcRead(mode, ecu, QueryStatus.OK, codes, q.raw, null)
                    }
                }
            })
        }
        if (out.isEmpty()) out.add(DtcRead(mode, "", QueryStatus.UNEXPECTED_RESPONSE, emptyList(), q.raw, "sem resposta positiva do serviço"))
        return out
    }

    /**
     * Foto das falhas OBD (somente leitura: 03, 07, 0A, 0101 e 0202). Nunca usa o modo 04.
     * Cada modulo que respondeu vira uma linha; sem resposta vira uma linha com o status.
     */
    fun dtcSnapshot(elm: Elm327, timeoutMs: Long = 1500): List<DtcRead> = DTC_MODES.flatMap { dtcRead(elm, it, timeoutMs) }

    /** Resultado da confirmacao com 0100: separa ECU viva, ECU que so recusou, silencio e problema do adaptador. */
    enum class Probe { ALIVE, NEGATIVE, NO_ANSWER, INVALID, ADAPTER }

    /**
     * Confirma se a central responde, com o 0100 (todo modulo OBD atende). So conta como viva uma resposta completa
     * da origem certa com eco 41 00 e os 4 bytes do bitmap; NRC da origem certa prova que ela responde (sem dados).
     */
    fun probeEcu(elm: Elm327, timeoutMs: Long, expectedRx: String?): Pair<Probe, QueryResult> {
        val q = elm.request("0100", timeoutMs, expectedRx)
        val kind = when (q.status) {
            QueryStatus.OK -> {
                val rel = if (expectedRx != null) q.responses.filterKeys { it == expectedRx } else q.responses
                if (rel.values.any { it.size >= 6 && it[0] == 0x41 && it[1] == 0x00 }) Probe.ALIVE else Probe.INVALID
            }
            QueryStatus.NEGATIVE_RESPONSE -> Probe.NEGATIVE
            QueryStatus.NO_DATA, QueryStatus.BUS_ERROR -> Probe.NO_ANSWER
            QueryStatus.PARSE_ERROR, QueryStatus.UNEXPECTED_RESPONSE -> Probe.INVALID
            else -> Probe.ADAPTER
        }
        return kind to q
    }

    /** VIN pelo 0902, so com resposta completa e eco certo. */
    fun readVin(elm: Elm327, timeoutMs: Long = 5000): String? {
        val q = elm.request("0902", timeoutMs)
        if (!q.ok) return null
        val data = firstEcu(q.responses, 0x49)?.takeIf { it.size >= 3 && it[1] == 0x02 } ?: return null
        val s = data.drop(3).filter { it in 33..126 }.map { it.toChar() }.joinToString("")
        return if (s.length >= 17) s.takeLast(17) else s.ifEmpty { null }
    }

    /** Enderecos CAN de modulos Renault/Dacia: pedido -> (resposta, nome). */
    val RENAULT_MODULES = linkedMapOf(
        "7E0" to ("7E8" to "Injecao (motor)"),
        "7E1" to ("7E9" to "Cambio automatico"),
        "740" to ("760" to "ABS/ESP"),
        "742" to ("762" to "Direcao eletrica"),
        "743" to ("763" to "Painel de instrumentos"),
        "744" to ("764" to "Ar-condicionado"),
        "745" to ("765" to "UCH (carroceria/imobilizador)"),
        "752" to ("772" to "Airbag"),
        "74D" to ("76D" to "Sensor de estacionamento"),
    )

    fun moduleAlive(elm: Elm327, tx: String, rx: String): Boolean {
        elm.send("ATSH$tx"); elm.send("ATCRA$rx")
        for ((req, ok) in listOf("3E00" to 0x7E, "1081" to 0x50, "10C0" to 0x50)) {
            for ((_, d) in elm.query(req, 1000)) if (d.isNotEmpty() && (d[0] == ok || d[0] == 0x7F)) return true
        }
        return false
    }

    /** Tenta ler falhas de um modulo via UDS (19) e KWP2000 (17/18). */
    fun moduleDtcs(elm: Elm327): Pair<String, List<String>>? {
        for ((req, pos) in listOf("1902FF" to 0x59, "1902AF" to 0x59, "17FF00" to 0x57, "1800FF00" to 0x58)) {
            for ((_, d) in elm.query(req, 2000)) {
                if (d.isEmpty() || d[0] != pos) continue
                val codes = mutableListOf<String>()
                if (pos == 0x59) {
                    val b = d.drop(3); var i = 0
                    while (i + 3 < b.size) { codes.add("${dtcToStr(b[i], b[i + 1])}-%02X (st %02X)".format(b[i + 2], b[i + 3])); i += 4 }
                } else {
                    val b = d.drop(2); var i = 0
                    while (i + 2 < b.size) { codes.add("${dtcToStr(b[i], b[i + 1])} (st %02X)".format(b[i + 2])); i += 3 }
                }
                return req to codes
            }
        }
        return null
    }

    /** Fotos de falhas de modulos Renault (so leitura, sem abrir sessao de diagnostico): rotulo -> pedido, resposta. */
    val FAULT_MODULES = mapOf("INJ" to ("7E0" to "7E8"), "UCH" to ("745" to "765"))

    /**
     * Falhas proprias de um modulo (19/17/18), com o status de cada pedido: sem resposta nunca vira "nenhuma falha".
     * Muda o cabecalho; quem chama restaura. Lanca IOException se o Bluetooth cair.
     */
    fun moduleDtcRead(elm: Elm327, label: String, timeoutMs: Long = 600): List<DtcRead> {
        val (tx, rx) = FAULT_MODULES.getValue(label)
        val a = elm.send("ATSH$tx"); val b = elm.send("ATCRA$rx")
        if (a.none { it.uppercase() == "OK" } || b.none { it.uppercase() == "OK" })
            return listOf(DtcRead(label, rx, QueryStatus.ADAPTER_ERROR, emptyList(), (a + b).joinToString(" "), "cabeçalho $tx não confirmado"))
        val out = mutableListOf<DtcRead>()
        for ((req, pos) in listOf("1902FF" to 0x59, "17FF00" to 0x57, "1800FF00" to 0x58, "1902AF" to 0x59)) {
            val q = elm.request(req, timeoutMs, rx)
            if (q.status == QueryStatus.TRANSPORT_ERROR) throw java.io.IOException(q.error ?: "Bluetooth")
            val d = q.responses[rx].orEmpty()
            val head = if (pos == 0x59) 3 else 2
            val size = if (pos == 0x59) 4 else 3
            if (q.ok && d.size >= head && d[0] == pos && (d.size - head) % size == 0) {
                val codes = d.drop(head).chunked(size).map { c ->
                    dtcToStr(c[0], c[1]) + (if (size == 4) "-%02X (st %02X)".format(c[2], c[3]) else " (st %02X)".format(c[2])) }
                return out + DtcRead("$label $req", rx, QueryStatus.OK, codes, q.raw, null)
            }
            out.add(DtcRead("$label $req", rx, if (q.ok) QueryStatus.PARSE_ERROR else q.status, emptyList(), q.raw, q.error))
            if (out.size == 2 && out.all { it.status == QueryStatus.NO_DATA }) break  // modulo mudo: nao gasta o tempo da falha
        }
        return out
    }

    /** Le um DID Renault (servico 22) na injecao. Precisa de ATSH7E0/ATCRA7E8 antes. */
    fun readRenault(elm: Elm327, did: String): List<Pair<RSig, Double>>? {
        val r = queryRenault(elm, did)
        return if (r.status == QueryStatus.OK) r.values.toList() else null
    }

    /** Como [readRenault], mas preserva o motivo da falha e o status de cada sinal. */
    fun queryRenault(elm: Elm327, did: String, timeoutMs: Long = 1500): DidResult {
        val q = elm.request("22$did", timeoutMs, RenaultDuster.RX, frames = if (elm.speed.countHint) 1 else null)
        if (!q.ok) return DidResult(did, q, emptyMap())
        val d = q.responses[RenaultDuster.RX].orEmpty()
        if (d.size < 4 || d[0] != 0x62 || "%02X%02X".format(d[1], d[2]) != did.uppercase())
            return DidResult(did, q.withStatus(QueryStatus.UNEXPECTED_RESPONSE, q.raw), emptyMap())
        return DidResult(did, q, decodeDid(did, d.drop(3)))
    }

    private fun decodeDid(did: String, payload: List<Int>): Map<RSig, Double> {
        val values = LinkedHashMap<RSig, Double>()
        for (sig in RenaultDuster.BY_DID[did].orEmpty()) sig.decode(payload)?.let { values[sig] = it }
        return values
    }

    /** Bytes de dados que a central mandou para o DID (sem o eco "62 DID DID"). */
    fun didLength(r: DidResult): Int = r.query.responses[RenaultDuster.RX].orEmpty().size - 3

    /**
     * Le varios DIDs num pedido so (22 + ate 3 DIDs). [lengths] = tamanho de cada um, aprendido na leitura individual.
     * So aceita a resposta com todos os DIDs, na ordem pedida e com o tamanho exato; qualquer outra coisa devolve
     * null, e quem chamou le um por um. Queda do Bluetooth volta em todos os resultados.
     */
    fun queryRenaultMulti(elm: Elm327, dids: List<String>, lengths: Map<String, Int>, timeoutMs: Long = 1500,
                          hint: Boolean = elm.speed.multiHint, retryPlain: Boolean = true): List<DidResult>? {
        val total = 1 + dids.sumOf { 2 + lengths.getValue(it) }
        val frames = if (total <= 7) 1 else 1 + (total - 6 + 6) / 7
        val q = elm.request("22" + dids.joinToString(""), timeoutMs, RenaultDuster.RX, if (hint) frames else null, retryPlain)
        if (q.status == QueryStatus.TRANSPORT_ERROR) return dids.map { DidResult(it, q, emptyMap()) }
        if (!q.ok) return null
        val d = q.responses[RenaultDuster.RX].orEmpty()
        if (d.size != total || d[0] != 0x62) return null
        var i = 1
        return dids.map { did ->
            if ("%02X%02X".format(d[i], d[i + 1]) != did.uppercase()) return null
            val end = i + 2 + lengths.getValue(did)
            DidResult(did, q, decodeDid(did, d.subList(i + 2, end))).also { i = end }
        }
    }

    /** Aponta o adaptador para a injecao (7E0 -> 7E8). Devolve false se o ELM327 nao confirmou com OK. */
    fun selectRenault(elm: Elm327): Boolean {
        val a = elm.send("ATSH${RenaultDuster.TX}")
        val b = elm.send("ATCRA${RenaultDuster.RX}")
        return a.any { it.uppercase() == "OK" } && b.any { it.uppercase() == "OK" }
    }

    /** Volta ao cabecalho funcional padrao. So faz sentido em CAN 11 bits; em outros protocolos nao mexe. */
    fun resetHeaders(elm: Elm327) {
        if (!elm.isCan) return
        elm.send("ATAR")
        if (elm.protocol in setOf("6", "8")) elm.send("ATSH7DF")
    }
}
