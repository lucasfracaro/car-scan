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
) {
    val latencyMs: Long get() = (finishedNanos - startedNanos) / 1_000_000
    val raw: String get() = lines.joinToString(" | ")
}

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
) {

    var protocol: String = ""
        private set
    var isCan: Boolean = false
        private set
    var log: ((String) -> Unit)? = null

    /**
     * Envia um comando e espera o prompt '>'. Lanca IOException se o Bluetooth cair.
     * Bytes atrasados de uma resposta anterior sao descartados antes do envio.
     */
    @Synchronized
    fun exchange(cmd: String, timeoutMs: Long = 5000): Exchange {
        while (input.available() > 0) input.read()
        val start = nanoTime()
        output.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
        output.flush()
        val sb = StringBuilder()
        val end = start + timeoutMs * 1_000_000
        val buf = ByteArray(256)
        var prompt = false
        while (nanoTime() < end) {
            if (input.available() > 0) {
                val n = input.read(buf)
                if (n < 0) throw IOException("conexão encerrada pelo adaptador")
                if (n > 0) sb.append(String(buf, 0, n, Charsets.US_ASCII))
                if (sb.contains('>')) { prompt = true; break }
            } else {
                Thread.sleep(5)
            }
        }
        val finished = nanoTime()
        val lines = sb.toString().replace(">", "").replace("\r", "\n").split("\n")
            .map { it.trim() }
            .filter {
                it.isNotEmpty() && it != cmd && !it.startsWith("SEARCHING") && !it.startsWith("BUS INIT")
            }
        log?.invoke(">> $cmd  << ${lines.joinToString(" | ")}${if (prompt) "" else "  [sem prompt]"}")
        return Exchange(cmd, lines, prompt, start, finished)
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
        val parsed = parse(ex.lines)
        val (status, err) = classify(cmd, ex, parsed, expectedRx)
        return QueryResult(cmd, status, parsed, ex, err)
    }

    /** Inicializa o adaptador. Devolve a versao e a resposta ao primeiro pedido (0100). */
    fun init(): Pair<String, List<String>> {
        send("ATZ", 3000)
        Thread.sleep(500)
        for (c in listOf("ATE0", "ATL0", "ATS1", "ATH1", "ATAT1", "ATSP0")) send(c)
        val version = send("ATI").joinToString(" ")
        val first = send("0100", 10000)
        protocol = send("ATDPN").joinToString("").uppercase().trimStart('A')
        isCan = protocol in setOf("6", "7", "8", "9", "A", "B", "C")
        return version to first
    }

    fun protocolName(): String = send("ATDP").joinToString(" ")

    fun batteryVoltage(): Double? = adapterVoltage().second

    /** Tensao medida pelo proprio ELM327 no conector OBD (ATRV), com status da leitura. */
    fun adapterVoltage(timeoutMs: Long = 1000): Pair<QueryResult, Double?> {
        val ex = try {
            exchange("ATRV", timeoutMs)
        } catch (e: IOException) {
            return QueryResult("ATRV", QueryStatus.TRANSPORT_ERROR, error = e.message) to null
        }
        val v = ex.lines.firstOrNull()?.uppercase()?.replace("V", "")?.trim()?.toDoubleOrNull()
        val status = when {
            !ex.promptReceived -> QueryStatus.TIMEOUT
            v != null -> QueryStatus.OK
            else -> textStatus(ex.lines) ?: QueryStatus.PARSE_ERROR
        }
        return QueryResult("ATRV", status, exchange = ex) to v
    }

    /** Agrupa os bytes de dados por modulo. Chave = cabecalho de quem respondeu (ex.: 7E8). */
    fun parse(lines: List<String>): Map<String, List<Int>> {
        val out = LinkedHashMap<String, List<Int>>()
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
        // remontagem ISO-TP
        for ((ecu, fl) in frames) {
            var payload = mutableListOf<Int>()
            var length: Int? = null
            for (f in fl) {
                if (f.isEmpty()) continue
                when (f[0] shr 4) {
                    0 -> { length = f[0] and 0x0F; payload = f.drop(1).take(length).toMutableList() }
                    1 -> if (f.size > 1) {
                        length = ((f[0] and 0x0F) shl 8) or f[1]; payload = f.drop(2).toMutableList()
                    }
                    2 -> payload.addAll(f.drop(1))
                }
            }
            out[ecu] = if (length != null) payload.take(length) else payload
        }
        return out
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
            if (relevant.values.any { it.isNotEmpty() }) return QueryStatus.UNEXPECTED_RESPONSE to ex.raw
            return QueryStatus.PARSE_ERROR to ex.raw
        }
    }
}
