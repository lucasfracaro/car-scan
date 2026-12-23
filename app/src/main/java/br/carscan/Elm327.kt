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

    /** Atalhos de leitura medidos nesta conexao (ver [FastRead]). */
    @Volatile var speed = ReadSpeed()
    /** Cabecalho apontado so para a injecao: so entao "1 resposta" quer dizer a resposta certa. */
    private var ecuHeader = false
    /** Pedidos em que o numero de respostas esperadas nao funcionou nesta conexao. */
    private val plainOnly = mutableSetOf<String>()

    fun nowNanos(): Long = nanoTime()

    private var needsResync = false
    private var failedResyncs = 0
    /** Texto do ATI na inicializacao (ex.: "ELM327 v1.5"): marca inequivoca de fronteira na ressincronizacao. */
    var idText: String? = null
        private set
    /** Assinatura da central (bytes da resposta ao 0100), para nao misturar capacidades de outra ECU. */
    var ecuSignature: String = ""
        private set
    /** Bytes que chegaram depois de um prompt, no mesmo pacote: nunca pertencem ao comando seguinte. */
    private val carry = StringBuilder()

    private fun drain(into: StringBuilder) {
        if (carry.isNotEmpty()) { into.append(carry); carry.clear() }
        while (input.available() > 0) {
            val b = input.read()
            if (b < 0) throw IOException("conexão encerrada pelo adaptador")
            into.append(b.toChar())
        }
    }

    /**
     * Le ate o primeiro prompt '>' ou ate o prazo. O que vier depois do prompt no mesmo pacote fica guardado
     * como orfao (vai para o descarte do proximo comando), em vez de ser misturado com esta resposta.
     */
    private fun readUntilPrompt(sb: StringBuilder, timeoutMs: Long): Boolean {
        fun feed(s: String): Boolean {
            val i = s.indexOf('>')
            if (i < 0) { sb.append(s); return false }
            sb.append(s, 0, i + 1)
            carry.append(s.substring(i + 1))
            return true
        }
        if (carry.isNotEmpty()) {
            val c = carry.toString(); carry.clear()
            if (feed(c)) return true
        }
        val end = nanoTime() + timeoutMs * 1_000_000
        val buf = ByteArray(256)
        while (nanoTime() < end) {
            if (input.available() > 0) {
                val n = input.read(buf)
                if (n < 0) throw IOException("conexão encerrada pelo adaptador")
                if (n > 0 && feed(String(buf, 0, n, Charsets.US_ASCII))) return true
            } else {
                Thread.sleep(2)
            }
        }
        return false
    }

    private fun isIdText(s: String): Boolean {
        val id = idText
        return if (!id.isNullOrBlank()) s.contains(id) else ID_REGEX.containsMatchIn(s.uppercase())
    }

    /**
     * Depois de um comando sem prompt, a resposta dele ainda pode chegar. Antes do proximo comando:
     * 1. espera o prompt pendente (pode ja ter chegado no descarte);
     * 2. envia ATI (so leitura) e so considera o canal limpo quando chega o texto de identificacao do adaptador
     *    seguido de prompt. Um prompt sem esse texto (resposta atrasada, STOPPED) e do comando anterior;
     * 3. espera um instante de silencio: se ainda chegar outro prompt, a fronteira nao e confiavel.
     * Tudo o que chegar nesse meio tempo e descartado como orfao. Tres ressincronizacoes sem sucesso =
     * adaptador travado ou Bluetooth morto (IOException): melhor reconectar do que arriscar misturar respostas.
     */
    private fun resync(orphan: StringBuilder) {
        if (!needsResync) return
        if (!orphan.contains('>')) readUntilPrompt(orphan, resyncMs)
        var ok = false
        var tries = 0
        while (!ok && tries < 2) {
            tries++
            output.write("ATI\r".toByteArray(Charsets.US_ASCII)); output.flush()
            val end = nanoTime() + resyncMs * 2 * 1_000_000
            while (!ok) {
                val left = (end - nanoTime()) / 1_000_000
                if (left <= 0) break
                val chunk = StringBuilder()
                val got = readUntilPrompt(chunk, left)
                orphan.append(chunk)
                if (!got) break
                if (isIdText(chunk.toString())) ok = true
            }
        }
        if (ok) {
            Thread.sleep(QUIET_MS)
            val tail = StringBuilder()
            drain(tail)
            orphan.append(tail)
            if (tail.contains('>')) ok = false  // chegou mais um prompt: fronteira incerta
        }
        if (ok) {
            needsResync = false
            failedResyncs = 0
        } else if (++failedResyncs >= 3) {
            throw IOException("adaptador não responde (sem fronteira segura após $failedResyncs ressincronizações)")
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
        // prompt solto sem comando pendente: algo chegou fora de ordem; so segue depois de ressincronizar
        if (orphan.contains('>')) needsResync = true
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
        if (cmd == "ATZ") ecuHeader = false
        if (cmd.startsWith("ATSH")) ecuHeader = cmd == "ATSH${RenaultDuster.TX}" && lines.any { it.uppercase() == "OK" }
        return Exchange(cmd, lines, prompt, start, finished, orph)
    }

    fun send(cmd: String, timeoutMs: Long = 5000): List<String> = exchange(cmd, timeoutMs).lines

    /**
     * Consulta de diagnostico (servico OBD/UDS em hexadecimal) com resultado estruturado.
     * Nunca lanca excecao de E/S: queda do Bluetooth vira [QueryStatus.TRANSPORT_ERROR].
     * [expectedRx] restringe a resposta a um modulo (ex.: 7E8).
     * [frames] = quadros esperados: vai como ultimo digito do pedido e o adaptador devolve o resultado assim que eles
     * chegam, sem esperar o prazo por mais respostas. So vale com o cabecalho apontado para a injecao. Se a resposta
     * vier cortada, recusada pelo adaptador ou "pendente", repete o pedido comum ([retryPlain]).
     */
    fun request(cmd: String, timeoutMs: Long = 5000, expectedRx: String? = null, frames: Int? = null,
                retryPlain: Boolean = true): QueryResult {
        if (frames == null || frames !in 1..15 || !ecuHeader || cmd in plainOnly) return requestOnce(cmd, cmd, timeoutMs, expectedRx)
        val fast = requestOnce(cmd, cmd + "%X".format(frames), timeoutMs, expectedRx)
        val suspect = fast.status == QueryStatus.PARSE_ERROR || fast.status == QueryStatus.UNEXPECTED_RESPONSE ||
            fast.status == QueryStatus.ADAPTER_ERROR ||
            (fast.status == QueryStatus.NEGATIVE_RESPONSE && fast.responses.values.any { it.size >= 3 && it[2] == 0x78 })
        if (!suspect || !retryPlain) return fast
        val plain = requestOnce(cmd, cmd, timeoutMs, expectedRx)
        if (plain.ok) plainOnly.add(cmd)
        return plain
    }

    /** [cmd] e o pedido logico (registrado na gravacao); [wire] e o texto enviado ao adaptador. */
    private fun requestOnce(cmd: String, wire: String, timeoutMs: Long, expectedRx: String?): QueryResult {
        val ex = try {
            exchange(wire, timeoutMs)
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
        idText = version.trim().takeIf { it.length >= 4 && ID_REGEX.containsMatchIn(it.uppercase()) }
        val first = send("0100", 10000)
        readProtocol()
        val firstOk = parse(first).entries.sortedBy { if (it.key == "7E8") "" else it.key }
            .firstOrNull { it.value.size >= 6 && it.value[0] == 0x41 && it.value[1] == 0x00 }
        ecuResponded = firstOk != null
        ecuSignature = firstOk?.let { (k, v) -> k + ":" + v.take(6).joinToString("") { "%02X".format(it) } } ?: ""
        initIssues = issues
        return version to first
    }

    /** true quando o ATDPN informou um protocolo de fato (com a ECU desligada no init o adaptador fica em "A0"). */
    val protocolDetected: Boolean get() = protocol.length == 1 && protocol != "0" && protocol[0] in "123456789ABC"

    private fun readProtocol() {
        val dpn = send("ATDPN").joinToString("").uppercase().trim()
        protocol = if (dpn.length == 2 && dpn[0] == 'A') dpn.substring(1) else dpn
        isCan = protocol in setOf("6", "7", "8", "9", "A", "B", "C")
    }

    /**
     * Rele o protocolo com ATDPN (so leitura) quando a central acorda depois do init: com a ignicao desligada no init,
     * o protocolo fica desconhecido e as respostas seriam interpretadas no formato errado. Devolve a mudanca
     * ("0 -> 6") ou null se nada mudou.
     */
    fun refreshProtocol(): String? {
        val before = protocol
        readProtocol()
        return if (protocol != before) "$before -> $protocol" else null
    }

    /** Atualiza a identificacao da ECU com uma resposta valida ao 0100. Devolve a mudanca ou null. */
    fun updateSignature(q: QueryResult): String? {
        val ok = q.responses.entries.sortedBy { if (it.key == "7E8") "" else it.key }
            .firstOrNull { it.value.size >= 6 && it.value[0] == 0x41 && it.value[1] == 0x00 } ?: return null
        val sig = ok.key + ":" + ok.value.take(6).joinToString("") { "%02X".format(it) }
        ecuResponded = true
        if (sig == ecuSignature) return null
        val before = ecuSignature.ifEmpty { "desconhecida" }
        ecuSignature = sig
        return "$before -> $sig"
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
     * Como [parse], validando a integridade: quadro unico com menos bytes do que declarou, primeiro quadro sem os
     * consecutivos, sequencia fora de ordem, quadro consecutivo depois de a mensagem terminar, quadro unico no meio
     * de uma mensagem, mais de uma resposta do mesmo modulo, byte invalido e checksum errado (protocolos nao CAN).
     * Modulo com problema fica fora de [Parsed.responses] e o motivo vai para [Parsed.issues].
     */
    fun parseDetailed(lines: List<String>): Parsed {
        val out = LinkedHashMap<String, List<Int>>()
        val issues = LinkedHashMap<String, String>()
        val frames = LinkedHashMap<String, MutableList<List<Int>>>()
        fun hex(t: String): Int? = if (t.length == 2) t.toIntOrNull(16) else null
        for (line in lines) {
            val up = line.uppercase()
            if (ERRORS.any { up.startsWith(it) }) continue
            val toks = up.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (toks.isEmpty()) continue
            if (isCan) {
                val (ecu, data) = when {
                    toks[0].length == 3 && toks[0].toIntOrNull(16) != null -> toks[0] to toks.drop(1)
                    toks.size > 4 && toks.take(4).all { hex(it) != null } -> toks.take(4).joinToString("") to toks.drop(4)
                    else -> continue
                }
                val bytes = data.map { hex(it) }
                if (bytes.any { it == null }) { issues.putIfAbsent(ecu, "byte inválido na resposta: $line"); continue }
                frames.getOrPut(ecu) { mutableListOf() }.add(bytes.map { it!! })
            } else {
                val b = toks.map { hex(it) }
                if (b.any { it == null } || b.size < 5) continue
                val bytes = b.map { it!! }
                val ecu = "%02X".format(bytes[2])
                if ((bytes.dropLast(1).sum() and 0xFF) != bytes.last()) {
                    issues.putIfAbsent(ecu, "checksum errado: $line"); continue
                }
                out[ecu] = (out[ecu] ?: emptyList()) + bytes.subList(3, bytes.size - 1)
            }
        }
        // remontagem ISO-TP com validacao, por modulo
        for ((ecu, fl) in frames) {
            if (ecu in issues) continue
            val messages = mutableListOf<List<Int>>()
            var payload = mutableListOf<Int>()
            var length = 0
            var inProgress = false
            var nextSeq = 1
            var issue: String? = null
            for (f in fl) {
                if (issue != null) break
                if (f.isEmpty()) continue
                when (f[0] shr 4) {
                    0 -> {
                        val len = f[0] and 0x0F
                        when {
                            inProgress -> issue = "quadro único no meio de uma mensagem de vários quadros"
                            len == 0 || len > 7 || f.size - 1 < len -> issue = "quadro truncado: declarou $len bytes, chegaram ${f.size - 1}"
                            else -> messages.add(f.subList(1, 1 + len))
                        }
                    }
                    1 -> when {
                        inProgress -> issue = "novo primeiro quadro antes de terminar a mensagem anterior"
                        f.size < 2 -> issue = "primeiro quadro incompleto"
                        else -> {
                            length = ((f[0] and 0x0F) shl 8) or f[1]
                            if (length < 8) issue = "primeiro quadro com tamanho inválido ($length)"
                            payload = f.drop(2).toMutableList(); nextSeq = 1; inProgress = true
                        }
                    }
                    2 -> {
                        val seq = f[0] and 0x0F
                        when {
                            !inProgress -> issue = "quadro consecutivo sem mensagem em andamento"
                            seq != nextSeq -> issue = "sequência ISO-TP fora de ordem (esperado $nextSeq, veio $seq)"
                            else -> {
                                nextSeq = (seq + 1) and 0x0F
                                payload.addAll(f.drop(1))
                                if (payload.size >= length) { messages.add(payload.take(length)); inProgress = false }
                            }
                        }
                    }
                    else -> issue = "PCI desconhecido %02X".format(f[0])
                }
            }
            if (issue == null && inProgress) issue = "resposta truncada: ${payload.size} de $length bytes"
            // "resposta pendente" (7F xx 78) antes da resposta final e normal; outras repeticoes nao
            val finals = messages.filterNot { it.size >= 3 && it[0] == 0x7F && it[2] == 0x78 }
            if (issue == null && finals.size > 1) issue = "mais de uma resposta do mesmo módulo"
            if (issue != null) issues[ecu] = issue
            else (finals.lastOrNull() ?: messages.lastOrNull())?.let { out[ecu] = it }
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
        private val ID_REGEX = Regex("ELM|STN|OBD|V\\d")
        private const val QUIET_MS = 10L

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
