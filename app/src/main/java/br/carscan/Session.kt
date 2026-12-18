package br.carscan

import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties

/** Relogio injetavel (testes). wallMs = hora do sistema, monoNanos = relogio monotonico. */
interface Clock {
    fun wallMs(): Long
    fun monoNanos(): Long

    companion object {
        val SYSTEM = object : Clock {
            override fun wallMs() = System.currentTimeMillis()
            override fun monoNanos() = System.nanoTime()
        }
    }
}

/**
 * Formato dos CSVs: separador virgula, decimal com ponto (Locale.US), texto entre aspas
 * quando tiver virgula, aspas ou quebra de linha (RFC 4180). Independe do idioma do celular.
 */
object Csv {
    const val SEP = ","

    fun esc(s: String): String =
        if (s.any { it == ',' || it == '"' || it == '\n' || it == '\r' || it == ';' }) "\"" + s.replace("\"", "\"\"") + "\"" else s

    fun line(cells: List<String>): String = cells.joinToString(SEP) { esc(it) }

    /** Numero com ate 3 casas (preserva 0,001 V do 0142), sem zeros inuteis, sempre com ponto. */
    fun number(v: Double): String =
        if (v.isNaN() || v.isInfinite()) "" else java.math.BigDecimal(v).setScale(3, java.math.RoundingMode.HALF_UP)
            .stripTrailingZeros().toPlainString().let { if (it == "-0") "0" else it }

    fun value(v: Any?): String = when (v) {
        null -> ""
        is Double -> number(v)
        is Float -> value(v.toDouble())
        else -> v.toString()
    }

    private val ISO = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US) }
    fun iso(ms: Long): String = ISO.get()!!.format(Date(ms))
}

/** Coluna fixa da tabela larga. [id] e estavel; [label] e o nome mostrado no cabecalho. */
data class Column(val id: String, val label: String, val unit: String = "")

/** Janela de uma tentativa de partida marcada pelo usuario. [endMs] nulo = ainda aberta. */
data class AttemptWindow(val id: String, val startMs: Long, val endMs: Long?, val outcome: String?)

/** Resultado informado pelo usuario ao fim de uma tentativa. */
object Outcome {
    const val STARTED = "PEGOU"
    const val NOT_STARTED = "NAO_PEGOU"
    const val INCONCLUSIVE = "INCONCLUSIVA"
}

/** Celula da tabela larga: valor (pode ser nulo) e o status da leitura. */
data class Cell(val value: Any?, val status: QueryStatus)

/**
 * Uma gravacao. Tudo e escrito em disco a cada ciclo (flush), de modo que uma excecao, queda do
 * Bluetooth ou o app sendo fechado nao apaga o que ja foi lido. Arquivos na pasta da sessao:
 *  - dados.csv     tabela larga, uma linha por ciclo, colunas fixas (valor + status de cada sinal)
 *  - amostras.csv  tabela longa, uma linha por leitura, com status, latencia e resposta bruta
 *  - eventos.csv   inicio/fim, tentativas de partida, perda/retorno de comunicacao, erros
 *  - sessao.properties  metadados e status (RECORDING enquanto grava, COMPLETE ou INCOMPLETE)
 */
class Session internal constructor(
    val dir: File,
    val id: String,
    val kind: String,
    val columns: List<Column>,
    private val clock: Clock,
    meta: Map<String, String>,
) : Closeable {
    private val startMono = clock.monoNanos()
    private val props = Properties()
    private val wide = writer("dados.csv")
    private val long = writer("amostras.csv")
    private val events = writer("eventos.csv")
    private var attemptSeq = 0
    private val windows = mutableListOf<AttemptWindow>()
    private var explicitProtection: String? = null
    var rows = 0
        private set
    var closed = false
        private set

    /** Recalcula o resumo quando o resultado de uma tentativa chega depois do fim da gravacao. */
    @Volatile var summaryProvider: (() -> List<String>)? = null

    /** Tentativa de partida marcada pelo usuario (null fora de uma tentativa). */
    @Volatile var attemptId: String? = null
        private set

    init {
        require(columns.map { it.id }.toSet().size == columns.size) { "colunas repetidas" }
        props.putAll(meta)
        props["schema_version"] = "2"
        props["session_id"] = id
        props["kind"] = kind
        props["started"] = Csv.iso(clock.wallMs())
        props["status"] = STATUS_RECORDING
        props["columns"] = columns.joinToString("|") { it.id }
        saveProps()
        wide.write(Csv.line(listOf("hora", "ms", "tentativa", "qualidade") +
            columns.flatMap { listOf(if (it.unit.isEmpty()) it.label else "${it.label} (${it.unit})", "${it.id}_status") }))
        wide.newLine()
        long.write(Csv.line(listOf("session_id", "tentativa", "hora", "ms", "ms_envio", "sinal", "pedido", "status",
            "valor", "unidade", "latencia_ms", "qualidade", "erro", "resposta_bruta")))
        long.newLine()
        events.write(Csv.line(listOf("hora", "ms", "evento", "tentativa", "detalhes")))
        events.newLine()
        flush()
        event("SESSION_START", kind)
    }

    private fun writer(name: String) =
        BufferedWriter(OutputStreamWriter(FileOutputStream(File(dir, name), true), Charsets.UTF_8))

    fun wallMs(): Long = clock.wallMs()

    fun elapsedMs(): Long = (clock.monoNanos() - startMono) / 1_000_000

    /**
     * Uma leitura individual (tabela longa). [attempt] = tentativa no momento do envio; se a marcacao mudou
     * entre o envio e a resposta, passe [quality] = "FRONTEIRA_TENTATIVA" para a amostra nao entrar nas contas.
     */
    @Synchronized
    fun sample(signal: String, unit: String, status: QueryStatus, value: Any?, q: QueryResult?,
               attempt: String? = attemptId, quality: String = "OK", wallMs: Long? = null, ms: Long? = null) {
        if (closed) return
        val sentMs = q?.exchange?.let { ((it.startedNanos - startMono) / 1_000_000).toString() } ?: ""
        long.write(Csv.line(listOf(id, attempt ?: "", Csv.iso(wallMs ?: clock.wallMs()), (ms ?: elapsedMs()).toString(), sentMs, signal,
            q?.command ?: "", status.name, if (status == QueryStatus.OK) Csv.value(value) else "", unit,
            q?.latencyMs?.toString() ?: "", quality, q?.error ?: "", q?.raw ?: "")))
        long.newLine()
    }

    /** Foto das falhas (falhas.csv), ex.: no inicio e no fim da gravacao. */
    @Synchronized
    fun dtc(label: String, reads: List<Obd.DtcRead>, announce: Boolean = true) {
        if (closed) return
        dtcRows(label, reads)
        if (announce) event("DTC_SNAPSHOT", dtcSummary(label, reads))
    }

    /** So as linhas de falhas.csv (gravadas uma a uma, sem esperar a foto inteira). */
    @Synchronized
    fun dtcRows(label: String, reads: List<Obd.DtcRead>) {
        if (closed) return
        val f = File(dir, "falhas.csv")
        val header = !f.exists()
        val sb = StringBuilder()
        if (header) sb.append(Csv.line(listOf("hora", "ms", "momento", "pedido", "modulo", "status", "codigos", "erro", "resposta_bruta"))).append("\n")
        for (r in reads) sb.append(Csv.line(listOf(Csv.iso(clock.wallMs()), elapsedMs().toString(), label, r.mode, r.ecu,
            r.status.name, r.codes.joinToString(" "), r.error ?: "", r.raw))).append("\n")
        f.appendText(sb.toString())
    }

    fun dtcSummary(label: String, reads: List<Obd.DtcRead>): String = "$label: " + reads.filter { it.status == QueryStatus.OK }
        .joinToString("; ") { "${it.mode}@${it.ecu} ${it.codes.joinToString(" ").ifEmpty { "nenhum" }}" }.ifEmpty { "sem resposta" }

    /** Grava o resumo em texto ao lado dos CSVs. */
    fun writeSummary(lines: List<String>) = File(dir, "resumo.txt").writeText(lines.joinToString("\n") + "\n")

    /** Uma linha da tabela larga. Coluna sem celula vira NOT_SAMPLED; nunca desalinha. */
    @Synchronized
    fun row(cells: Map<String, Cell>, wallMs: Long = clock.wallMs(), ms: Long = elapsedMs(), quality: String = "OK",
            attempt: String? = attemptId) {
        if (closed) return
        val unknown = cells.keys - columns.map { it.id }.toSet()
        require(unknown.isEmpty()) { "colunas desconhecidas: $unknown" }
        val out = mutableListOf(Csv.iso(wallMs), ms.toString(), attempt ?: "", quality)
        for (c in columns) {
            val cell = cells[c.id] ?: Cell(null, QueryStatus.NOT_SAMPLED)
            out.add(if (cell.status == QueryStatus.OK) Csv.value(cell.value) else "")
            out.add(cell.status.name)
        }
        check(out.size == 4 + 2 * columns.size)
        wide.write(Csv.line(out)); wide.newLine()
        rows++
        flush()
    }

    @Synchronized
    fun event(type: String, details: String = "") {
        if (closed) return
        events.write(Csv.line(listOf(Csv.iso(clock.wallMs()), elapsedMs().toString(), type, attemptId ?: "", details)))
        events.newLine()
        flush()
    }

    /** Liga/desliga a janela de tentativa de partida. Devolve o id da tentativa aberta, ou null se fechou. */
    @Synchronized
    fun toggleAttempt(): String? {
        val cur = attemptId
        return if (cur == null) {
            val id = "T${++attemptSeq}"
            attemptId = id
            windows.add(AttemptWindow(id, elapsedMs(), null, null))
            event("ATTEMPT_STARTED", "marcado pelo usuário")
            id
        } else {
            event("ATTEMPT_ENDED", "marcado pelo usuário")
            endWindow(cur)
            attemptId = null
            null
        }
    }

    private fun endWindow(id: String) {
        val i = windows.indexOfLast { it.id == id }
        if (i >= 0 && windows[i].endMs == null) windows[i] = windows[i].copy(endMs = elapsedMs())
    }

    /**
     * Registra se o motor pegou na tentativa [attempt] (ver [Outcome]). Se a gravacao ja terminou, o resultado
     * e acrescentado ao eventos.csv e ao sessao.properties e o resumo e refeito.
     */
    @Synchronized
    fun setOutcome(attempt: String, outcome: String): Boolean {
        val i = windows.indexOfLast { it.id == attempt }
        if (i < 0) return false
        windows[i] = windows[i].copy(outcome = outcome)
        val line = Csv.line(listOf(Csv.iso(clock.wallMs()), elapsedMs().toString(), "ATTEMPT_RESULT", attempt,
            outcome + if (closed) " (informado depois do fim da gravação)" else ""))
        if (!closed) {
            events.write(line); events.newLine(); flush()
            return true
        }
        runCatching { File(dir, "eventos.csv").appendText(line + "\n") }
        // relê o arquivo: a exportacao (SessionStore.markExported) pode te-lo mudado depois do fechamento
        runCatching { File(dir, "sessao.properties").takeIf { it.exists() }?.inputStream()?.use { props.load(it) } }
        props["resultado_$attempt"] = outcome
        // a copia exportada nao tem este resultado: a limpeza volta a tratar a sessao como nao exportada
        props.remove("exported")?.let { props["exportada_antes_do_resultado"] = it.toString() }
        props.remove("protegida")
        protection()?.let { props["protegida"] = it }
        runCatching { saveProps() }
        summaryProvider?.let { p -> runCatching { writeSummary(p()) } }
        return true
    }

    /** Evento que pode chegar depois do fechamento (ex.: resultado de uma marcacao feita antes da gravacao). */
    @Synchronized
    fun note(type: String, details: String, meta: Map<String, String> = emptyMap()): Boolean {
        if (!closed) { event(type, details); if (meta.isNotEmpty()) putMeta(meta); return true }
        val ok = runCatching { File(dir, "eventos.csv").appendText(Csv.line(listOf(Csv.iso(clock.wallMs()), elapsedMs().toString(), type, "", details)) + "\n") }.isSuccess
        // informacao nova depois do fechamento: a copia ja exportada fica desatualizada
        runCatching { File(dir, "sessao.properties").takeIf { it.exists() }?.inputStream()?.use { props.load(it) } }
        props.putAll(meta)
        props.remove("exported")?.let { props["exportada_antes_do_resultado"] = it.toString() }
        return runCatching { saveProps() }.isSuccess && ok
    }

    /**
     * Motivo para a limpeza nao apagar a sessao: tentativa que nao pegou, inconclusiva ou SEM RESULTADO informado
     * (a pane real pode acontecer sem ninguem responder a notificacao), gravacao incompleta ou protecao explicita
     * (ex.: perda da ECU confirmada). Null quando todas as tentativas pegaram.
     */
    private fun protection(): String? {
        explicitProtection?.let { return it }
        windows.firstOrNull { it.outcome == Outcome.NOT_STARTED || it.outcome == Outcome.INCONCLUSIVE }
            ?.let { return "tentativa ${it.id} ${it.outcome}" }
        windows.firstOrNull { it.outcome == null }?.let { return "tentativa ${it.id} sem resultado informado" }
        if (props.getProperty("incompleta") == "true") return "gravação incompleta"
        return null
    }

    /** Acrescenta metadados em sessao.properties. */
    @Synchronized
    fun putMeta(m: Map<String, String>) {
        props.putAll(m)
        runCatching { saveProps() }
    }

    /** Marca a sessao como evidencia importante: a limpeza automatica nao apaga (ver [Retention]). */
    @Synchronized
    fun protect(reason: String) {
        if (explicitProtection == null) explicitProtection = reason
        if (props.getProperty("protegida") == null) props["protegida"] = reason
        if (closed) runCatching { saveProps() }
    }

    /** Ultima tentativa marcada (aberta ou fechada). */
    val lastAttempt: AttemptWindow? @Synchronized get() = windows.lastOrNull()

    @Synchronized
    fun attemptWindows(): List<AttemptWindow> = windows.toList()

    @Synchronized
    fun flush() { wide.flush(); long.flush(); events.flush() }

    /** Fecha a sessao. [complete] = false marca como incompleta (erro, desconexao). */
    @Synchronized
    fun close(reason: String, complete: Boolean = true) {
        if (closed) return
        attemptId?.let { event("ATTEMPT_ENDED", "fim da sessão"); endWindow(it); attemptId = null }
        for (w in windows) if (w.outcome != null) props["resultado_${w.id}"] = w.outcome
        if (!complete) props["incompleta"] = "true"
        if (props.getProperty("protegida") == null) protection()?.let { props["protegida"] = it }
        event("SESSION_END", reason)
        closed = true
        listOf(wide, long, events).forEach { runCatching { it.close() } }
        props["status"] = if (complete) STATUS_COMPLETE else STATUS_INCOMPLETE
        props["ended"] = Csv.iso(clock.wallMs())
        props["end_reason"] = reason
        props["rows"] = rows.toString()
        saveProps()
    }

    override fun close() = close("encerrada")

    private fun saveProps() = writeProps(File(dir, "sessao.properties"), props)

    companion object {
        const val STATUS_RECORDING = "RECORDING"
        const val STATUS_COMPLETE = "COMPLETE"
        const val STATUS_INCOMPLETE = "INCOMPLETE"
        val FILES = listOf("dados.csv", "amostras.csv", "eventos.csv", "falhas.csv", "resumo.txt", "sessao.properties")

        /** Grava num temporario e troca de uma vez: nunca deixa o arquivo pela metade. Lanca erro se nao conseguir. */
        fun writeProps(f: File, p: Properties) {
            val tmp = File(f.parentFile, f.name + ".tmp")
            FileOutputStream(tmp).use { out -> p.store(out, "Car Scan"); out.fd.sync() }
            try {
                java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            } catch (e: Exception) {
                java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}

/** Resumo de uma sessao ja gravada em disco. */
data class SessionInfo(
    val dir: File, val id: String, val kind: String, val status: String, val endReason: String?, val exported: Boolean,
    /** Motivo para a limpeza automatica nao apagar (tentativa que nao pegou, perda da ECU, incompleta). */
    val protectedReason: String? = null,
)

/** Guarda as sessoes na area privada do app (uma pasta por sessao; nunca sobrescreve). */
class SessionStore(val root: File, private val clock: Clock = Clock.SYSTEM) {

    fun start(kind: String, columns: List<Column>, meta: Map<String, String> = emptyMap()): Session {
        root.mkdirs()
        val base = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(clock.wallMs())) + "_" + kind
        var name = base
        var i = 2
        while (File(root, name).exists()) name = base + "_" + i++
        val dir = File(root, name).apply { mkdirs() }
        return Session(dir, name, kind, columns, clock, meta)
    }

    fun list(): List<SessionInfo> =
        (root.listFiles()?.filter { it.isDirectory } ?: emptyList()).sortedBy { it.name }.mapNotNull { info(it) }

    fun info(dir: File): SessionInfo? {
        val f = File(dir, "sessao.properties")
        if (!f.exists()) return null
        val p = Properties().apply { FileInputStream(f).use { load(it) } }
        return SessionInfo(dir, p.getProperty("session_id", dir.name), p.getProperty("kind", ""),
            p.getProperty("status", ""), p.getProperty("end_reason"), p.getProperty("exported") != null, p.getProperty("protegida"))
    }

    private fun updateProps(dir: File, change: (Properties) -> Unit) {
        val f = File(dir, "sessao.properties")
        val p = Properties().apply { FileInputStream(f).use { load(it) } }
        change(p)
        Session.writeProps(f, p)
    }

    /** Registra que a sessao foi copiada para Downloads. */
    fun markExported(dir: File) = updateProps(dir) { it["exported"] = Csv.iso(clock.wallMs()) }

    /** Sessoes incompletas que ainda nao foram exportadas (ex.: app fechado no meio da gravacao). */
    fun unexportedIncomplete(): List<SessionInfo> = list().filter { it.status == Session.STATUS_INCOMPLETE && !it.exported }

    /**
     * Sessoes que ficaram em RECORDING (app fechado/morto durante a gravacao) sao marcadas como
     * INCOMPLETE, com um evento no fim do eventos.csv. Os dados ja gravados sao mantidos.
     */
    fun recoverIncomplete(exclude: Set<File> = emptySet()): List<SessionInfo> =
        list().filter { it.status == Session.STATUS_RECORDING && it.dir.absolutePath !in exclude.map { f -> f.absolutePath } }.map { s ->
        val reason = "app fechado durante a gravação (recuperada)"
        updateProps(s.dir) { p ->
            p["status"] = Session.STATUS_INCOMPLETE
            p["end_reason"] = reason
            p["recovered"] = Csv.iso(clock.wallMs())
            if (p.getProperty("protegida") == null) p["protegida"] = "gravação interrompida"
        }
        File(s.dir, "eventos.csv").appendText(
            Csv.line(listOf(Csv.iso(clock.wallMs()), "", "SESSION_RECOVERED", "", "sessão interrompida; dados preservados")) + "\n")
        s.copy(status = Session.STATUS_INCOMPLETE, endReason = reason)
    }
}

/**
 * Estado das tarefas da tela. PARAR muda para STOPPING; uma nova tarefa so pode comecar depois que a
 * anterior terminou de fechar os arquivos (IDLE). Evita que o fim da tarefa velha desligue a nova.
 */
class JobGate {
    enum class State { IDLE, RUNNING, STOPPING }

    @Volatile var state: State = State.IDLE
        private set

    val isRunning: Boolean get() = state == State.RUNNING

    @Synchronized
    fun tryStart(): Boolean {
        if (state != State.IDLE) return false
        state = State.RUNNING
        return true
    }

    @Synchronized
    fun stop() { if (state == State.RUNNING) state = State.STOPPING }

    @Synchronized
    fun finish() { state = State.IDLE }
}
