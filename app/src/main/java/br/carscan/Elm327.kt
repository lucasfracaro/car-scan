package br.carscan

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Estado de uma consulta. Separa "o carro respondeu" de cada tipo de falha, para que
 * ausência de comunicação nunca seja confundida com leitura válida igual a zero.
 */
enum class QueryStatus {
    OK,
    /** O ELM327 respondeu "NO DATA": ninguém respondeu no barramento dentro do prazo do adaptador. */
    NO_DATA,
    /** O adaptador não devolveu o prompt '>' dentro do prazo. */
    TIMEOUT,
    /** A central respondeu 7F (resposta negativa), com o código NRC em [QueryResult.error]. */
    NEGATIVE_RESPONSE,
    /** CAN ERROR, BUS ERROR, UNABLE TO CONNECT etc. */
    BUS_ERROR,
    /** "?", "ERROR", "STOPPED", BUFFER FULL: problema no próprio adaptador ou no comando. */
    ADAPTER_ERROR,
    /** O canal Bluetooth caiu (exceção de E/S). */
    TRANSPORT_ERROR,
    /** Houve resposta, mas não foi possível decodificá-la (curta, truncada, formato estranho). */
    PARSE_ERROR,
    /** Houve resposta positiva, mas de outro serviço/PID/DID que não o pedido. */
    UNEXPECTED_RESPONSE,
    /** A leitura não foi feita (ex.: o usuário tocou PARAR no meio do ciclo). */
    NOT_SAMPLED,
}

/** Uma troca bruta comando -> resposta com o adaptador. */
data class Exchange(
    val command: String,
    val lines: List<String>,
    val promptReceived: Boolean,
    val startedNanos: Long,
    val finishedNanos: Long,
    /** Bytes descartados antes do envio (resposta atrasada de um comando anterior). */
    val orphan: String = "",
) {
    val latencyMs: Long get() = (finishedNanos - startedNanos) / 1_000_000
    val raw: String get() = lines.joinToString(" | ")
}

/** Bytes por modulo e problemas de integridade encontrados (quadro truncado, sequencia ISO-TP errada...). */
data class Parsed(val responses: Map<String, List<Int>>, val issues: Map<String, String>)

/** Resultado estruturado de uma consulta: status, texto bruto, latência e bytes por módulo. */
data class QueryResult(
    val command: String,
    val status: QueryStatus,
    val responses: Map<String, List<Int>> = emptyMap(),
    val exchange: Exchange? = null,
    val error: String? = null,
) {
    val raw: String get() = exchange?.raw ?: ""
    val latencyMs: Long? get() = exchange?.latencyMs
    val ok: Boolean get() = status == QueryStatus.OK
    fun withStatus(s: QueryStatus, err: String? = error) = copy(status = s, error = err)
}

/** Comunicacao com o adaptador ELM327 (mesma logica do desktop/obd_scan.py). */
class Elm327(
    private val input: InputStream,
    private val output: OutputStream,
    private val nanoTime: () -> Long = System::nanoTime,
    /** Quanto esperar pelo prompt pendente de um comando que estourou o tempo antes de enviar outro. */
    private val resyncMs: Long = 400,
) {

    /** Protocolo pelo ATDPN, sem o "A" de automatico (ex.: "6", "A" = J1939). */
    var protocol: String = ""
        private set
    var isCan: Boolean = false
        private set
    /** CAN 11 bits (protocolos 6 e 8): o unico em que os enderecos 7E0/7E8 do app valem. */
    val isCan11: Boolean get() = protocol == "6" || protocol == "8"
    /** Comandos de inicializacao que o adaptador nao confirmou. */
    var initIssues: List<String> = emptyList()
        private set
    /** Se a central respondeu ao 0100 na inicializacao (adaptador pronto != ECU pronta). */
    var ecuResponded: Boolean = false
        private set
    var log: ((String) -> Unit)? = null

    private var needsResync = false
    private var failedResyncs = 0

    private fun drain(into: StringBuilder) {
        while (input.available() > 0) {
            val b = input.read()
            if (b < 0) throw IOException("conexão encerrada pelo adaptador")
            into.append(b.toChar())
        }
    }

    /** Le ate o prompt '>' ou ate o prazo. */
    private fun readUntilPrompt(sb: StringBuilder, timeoutMs: Long): Boolean {
        val end = nanoTime() + timeoutMs * 1_000_000
        val buf = ByteArray(256)
        while (nanoTime() < end) {
            if (input.available() > 0) {
                val n = input.read(buf)
                if (n < 0) throw IOException("conexão encerrada pelo adaptador")
                if (n > 0) sb.append(String(buf, 0, n, Charsets.US_ASCII))
                if (sb.contains('>')) return true
            } else {
                Thread.sleep(2)
            }
        }
        return false
    }

    /**
     * Depois de um comando sem prompt, a resposta dele ainda pode chegar. Antes do proximo comando:
     * espera o prompt pendente; se nao vier, envia ATI (so leitura) e espera o prompt dele. Tudo o que
     * chegar nesse meio tempo e descartado como orfao, para nunca ser atribuido ao comando seguinte.
     * Tres ressincronizacoes seguidas sem prompt = adaptador travado ou Bluetooth morto (IOException).
     */
    private fun resync(orphan: StringBuilder) {
        if (!needsResync) return
        var ok = readUntilPrompt(orphan, resyncMs)
        if (!ok) {
            output.write("ATI\r".toByteArray(Charsets.US_ASCII)); output.flush()
            ok = readUntilPrompt(orphan, resyncMs * 2)
        }
        if (ok) {
            needsResync = false
            failedResyncs = 0
            Thread.sleep(5)
            drain(orphan)
        } else if (++failedResyncs >= 3) {
            throw IOException("adaptador não responde (sem prompt após $failedResyncs ressincronizações)")
        }
    }

    /**
     * Envia um comando e espera o prompt '>'. Lanca IOException se o Bluetooth cair ou o adaptador travar.
     * So um comando fica em voo; bytes de respostas anteriores sao descartados e registrados em [Exchange.orphan].
     */
    @Synchronized
    fun exchange(cmd: String, timeoutMs: Long = 5000): Exchange {
        val orphan = StringBuilder()
        drain(orphan)
        resync(orphan)
        if (needsResync) {
            // adaptador ainda sem prompt: nao envia nada que possa misturar respostas
            val t = nanoTime()
            log?.invoke(">> $cmd  [não enviado: adaptador sem prompt]")
            return Exchange(cmd, emptyList(), false, t, t, orphan.toString().trim())
        }
        drain(orphan)
        val start = nanoTime()
        output.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
        output.flush()
        val sb = StringBuilder()
        val prompt = readUntilPrompt(sb, timeoutMs)
        val finished = nanoTime()
        if (!prompt) needsResync = true
        val lines = sb.toString().replace(">", "").replace("\r", "\n").split("\n")
            .map { it.trim() }
            .filter {
                it.isNotEmpty() && it != cmd && !it.startsWith("SEARCHING") && !it.startsWith("BUS INIT")
            }
        val orph = orphan.toString().replace(">", " ").replace("\r", " ").replace(Regex("\\s+"), " ").trim()
        log?.invoke(">> $cmd  << ${lines.joinToString(" | ")}${if (prompt) "" else "  [sem prompt]"}" +
            if (orph.isNotEmpty()) "  [descartado: $orph]" else "")
        return Exchange(cmd, lines, prompt, start, finished, orph)
    }

    fun send(cmd: String, timeoutMs: Long = 5000): List<String> = exchange(cmd, timeoutMs).lines

    /**
     * Consulta de diagnostico (servico OBD/UDS em hexadecimal) com resultado estruturado.
     * Nunca lanca excecao de E/S: queda do Bluetooth vira [QueryStatus.TRANSPORT_ERROR].
     * [expectedRx] restringe a resposta a um modulo (ex.: 7E8).
     */
    fun request(cmd: String, timeoutMs: Long = 5000, expectedRx: String? = null): QueryResult {
        val ex = try {
            exchange(cmd, timeoutMs)
        } catch (e: IOException) {
            return QueryResult(cmd, QueryStatus.TRANSPORT_ERROR, error = e.message ?: e.javaClass.simpleName)
        }
        val parsed = parseDetailed(ex.lines)
        var (status, err) = classify(cmd, ex, parsed.responses, expectedRx)
        if (status != QueryStatus.OK && status != QueryStatus.NEGATIVE_RESPONSE && status != QueryStatus.TIMEOUT) {
            val issue = parsed.issues.entries.firstOrNull { expectedRx == null || it.key == expectedRx }
            if (issue != null) { status = QueryStatus.PARSE_ERROR; err = "${issue.key}: ${issue.value}" }
        }
        if (ex.orphan.isNotEmpty()) err = listOfNotNull(err, "descartado antes do envio: ${ex.orphan}").joinToString("; ")
        return QueryResult(cmd, status, parsed.responses, ex, err)
    }

    /** Inicializa o adaptador. Devolve a versao e a resposta ao primeiro pedido (0100). */
    fun init(): Pair<String, List<String>> {
        val issues = mutableListOf<String>()
        val z = send("ATZ", 3000)
        if (z.none { it.uppercase().contains("ELM") }) issues.add("ATZ: ${z.joinToString(" ")}")
        Thread.sleep(500)
        for (c in listOf("ATE0", "ATL0", "ATS1", "ATH1", "ATAT1", "ATSP0")) {
            val r = send(c)
            if (r.none { it.uppercase().endsWith("OK") }) issues.add("$c: ${r.joinToString(" ").ifEmpty { "sem resposta" }}")
        }
        val version = send("ATI").joinToString(" ")
        val first = send("0100", 10000)
        val dpn = send("ATDPN").joinToString("").uppercase().trim()
        protocol = if (dpn.length == 2 && dpn[0] == 'A') dpn.substring(1) else dpn
        isCan = protocol in setOf("6", "7", "8", "9", "A", "B", "C")
        ecuResponded = parse(first).values.any { it.isNotEmpty() && it[0] == 0x41 }
        initIssues = issues
        return version to first
    }

    fun protocolName(): String = send("ATDP").joinToString(" ")

    fun batteryVoltage(): Double? = adapterVoltage().second

    /** Tensao medida pelo proprio ELM327 no conector OBD (ATRV). O valor so vem com status OK. */
    fun adapterVoltage(timeoutMs: Long = 1000): Pair<QueryResult, Double?> {
        val ex = try {
            exchange("ATRV", timeoutMs)
        } catch (e: IOException) {
            return QueryResult("ATRV", QueryStatus.TRANSPORT_ERROR, error = e.message) to null
        }
        val v = ex.lines.firstOrNull()?.uppercase()?.replace("V", "")?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() }
        val status = when {
            !ex.promptReceived -> QueryStatus.TIMEOUT
            v != null -> QueryStatus.OK
            else -> textStatus(ex.lines) ?: QueryStatus.PARSE_ERROR
        }
        val err = if (status != QueryStatus.OK && v != null) "valor $v V descartado (resposta incompleta)" else null
        return QueryResult("ATRV", status, exchange = ex, error = err) to v.takeIf { status == QueryStatus.OK }
    }

    /** Agrupa os bytes de dados por modulo. Chave = cabecalho de quem respondeu (ex.: 7E8). */
    fun parse(lines: List<String>): Map<String, List<Int>> = parseDetailed(lines).responses

    /**
     * Como [parse], validando a integridade CAN/ISO-TP: quadro unico com menos bytes do que declarou,
     * primeiro quadro sem os consecutivos, sequencia fora de ordem ou repetida. Modulo com problema fica
     * fora de [Parsed.responses] e o motivo vai para [Parsed.issues].
     */
    fun parseDetailed(lines: List<String>): Parsed {
        val out = LinkedHashMap<String, List<Int>>()
        val issues = LinkedHashMap<String, String>()
        val frames = LinkedHashMap<String, MutableList<List<Int>>>()
        for (line in lines) {
            val up = line.uppercase()
            if (ERRORS.any { up.startsWith(it) }) continue
            val toks = up.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (toks.isEmpty()) continue
            try {
                if (isCan) {
                    if (toks[0].length == 3) {
                        frames.getOrPut(toks[0]) { mutableListOf() }
                            .add(toks.drop(1).map { it.toInt(16) })
                    } else if (toks.size > 4) {
                        frames.getOrPut(toks.take(4).joinToString("")) { mutableListOf() }
                            .add(toks.drop(4).map { it.toInt(16) })
                    }
                } else {
                    val b = toks.map { it.toInt(16) }
                    if (b.size < 5) continue
                    val ecu = "%02X".format(b[2])
                    out[ecu] = (out[ecu] ?: emptyList()) + b.subList(3, b.size - 1)
                }
            } catch (e: NumberFormatException) {
                continue
            }
        }
        // remontagem ISO-TP com validacao
        for ((ecu, fl) in frames) {
            var payload = mutableListOf<Int>()
            var length: Int? = null
            var nextSeq = 1
            var issue: String? = null
            for (f in fl) {
                if (f.isEmpty()) continue
                when (f[0] shr 4) {
                    0 -> {
                        val len = f[0] and 0x0F
                        if (len == 0 || f.size - 1 < len) issue = "quadro truncado: declarou $len bytes, chegaram ${f.size - 1}"
                        length = len; payload = f.drop(1).take(len).toMutableList()
                    }
                    1 -> {
                        if (f.size < 2) { issue = "primeiro quadro incompleto"; continue }
                        length = ((f[0] and 0x0F) shl 8) or f[1]; payload = f.drop(2).toMutableList(); nextSeq = 1
                    }
                    2 -> {
                        val seq = f[0] and 0x0F
                        if (length == null) issue = "quadro consecutivo sem primeiro quadro"
                        else if (seq != nextSeq) issue = "sequência ISO-TP fora de ordem (esperado $nextSeq, veio $seq)"
                        nextSeq = (seq + 1) and 0x0F
                        payload.addAll(f.drop(1))
                    }
                    else -> issue = "PCI desconhecido %02X".format(f[0])
                }
            }
            val len = length
            if (issue == null && len != null && payload.size < len) issue = "resposta truncada: ${payload.size} de $len bytes"
            if (issue != null) issues[ecu] = issue
            else out[ecu] = if (len != null) payload.take(len) else payload
        }
        return Parsed(out, issues)
    }

    fun query(cmd: String, timeoutMs: Long = 5000) = parse(send(cmd, timeoutMs))
    companion object {
        private val ERRORS = listOf(
            "NO DATA", "UNABLE TO CONNECT", "CAN ERROR", "BUS ERROR", "BUS BUSY", "STOPPED",
            "ERROR", "?", "FB ERROR", "DATA ERROR", "BUFFER FULL", "<RX ERROR"
        )
        private val BUS_ERRORS = listOf(
            "UNABLE TO CONNECT", "CAN ERROR", "BUS ERROR", "BUS BUSY", "FB ERROR", "DATA ERROR", "<RX ERROR"
        )
        private val ADAPTER_ERRORS = listOf("STOPPED", "BUFFER FULL", "ERROR", "?")

        /** Status a partir das mensagens de texto do ELM327, ou null se nao houver nenhuma conhecida. */
        fun textStatus(lines: List<String>): QueryStatus? {
            val up = lines.map { it.uppercase() }
            return when {
                up.any { it.startsWith("NO DATA") } -> QueryStatus.NO_DATA
                up.any { l -> BUS_ERRORS.any { l.startsWith(it) } } -> QueryStatus.BUS_ERROR
                up.any { l -> ADAPTER_ERRORS.any { l.startsWith(it) } } -> QueryStatus.ADAPTER_ERROR
                else -> null
            }
        }

        /** Classifica a resposta a um pedido de diagnostico (ex.: "010C", "222016"). */
        fun classify(
            cmd: String, ex: Exchange, parsed: Map<String, List<Int>>, expectedRx: String? = null,
        ): Pair<QueryStatus, String?> {
            if (!ex.promptReceived) return QueryStatus.TIMEOUT to "sem prompt em ${ex.latencyMs} ms"
            val service = cmd.take(2).toIntOrNull(16)
            val relevant = if (expectedRx != null) parsed.filterKeys { it == expectedRx } else parsed
            if (service != null) {
                if (relevant.values.any { it.isNotEmpty() && it[0] == service + 0x40 }) return QueryStatus.OK to null
                relevant.values.firstOrNull { it.size >= 3 && it[0] == 0x7F && it[1] == service }?.let {
                    return QueryStatus.NEGATIVE_RESPONSE to "NRC 0x%02X".format(it[2])
                }
            }
            textStatus(ex.lines)?.let { return it to ex.raw }
            if (ex.lines.isEmpty()) return QueryStatus.NO_DATA to "resposta vazia"
            if (expectedRx != null && relevant.isEmpty() && parsed.isNotEmpty())
                return QueryStatus.NO_DATA to "$expectedRx não respondeu; responderam ${parsed.keys.joinToString(", ")}"
            if (relevant.values.any { it.isNotEmpty() }) return QueryStatus.UNEXPECTED_RESPONSE to ex.raw
            return QueryStatus.PARSE_ERROR to ex.raw
        }
    }
}
