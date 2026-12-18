package br.carscan

import java.io.File

/** Parser CSV RFC 4180 minimo para conferir os arquivos gerados. */
fun parseCsv(text: String): List<List<String>> {
    val rows = mutableListOf<List<String>>()
    var row = mutableListOf<String>()
    val cell = StringBuilder()
    var quoted = false
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (quoted) {
            if (c == '"' && i + 1 < text.length && text[i + 1] == '"') { cell.append('"'); i++ }
            else if (c == '"') quoted = false
            else cell.append(c)
        } else when (c) {
            '"' -> quoted = true
            ',' -> { row.add(cell.toString()); cell.clear() }
            '\n' -> { row.add(cell.toString()); cell.clear(); rows.add(row); row = mutableListOf() }
            '\r' -> {}
            else -> cell.append(c)
        }
        i++
    }
    if (cell.isNotEmpty() || row.isNotEmpty()) { row.add(cell.toString()); rows.add(row) }
    return rows
}

fun csv(dir: File, name: String) = parseCsv(File(dir, name).readText())

/** Le a tabela larga como lista de mapas cabecalho -> valor. */
fun wideRows(dir: File): List<Map<String, String>> {
    val all = csv(dir, "dados.csv")
    val head = all.first()
    return all.drop(1).map { r ->
        check(r.size == head.size) { "linha com ${r.size} colunas, cabeçalho tem ${head.size}: $r" }
        head.zip(r).toMap()
    }
}

/** Le a tabela longa (amostras.csv) como lista de mapas cabecalho -> valor. */
fun longRows(dir: File): List<Map<String, String>> {
    val all = csv(dir, "amostras.csv")
    return all.drop(1).map { all.first().zip(it).toMap() }
}

fun props(dir: File) = java.util.Properties().apply { File(dir, "sessao.properties").inputStream().use { load(it) } }

/** Adaptador simulado ja inicializado em CAN; [ecu] responde aos pedidos de diagnostico. */
fun connectedElm(ecu: (String) -> String?): Pair<FakeElm, Elm327> {
    var initializing = true
    val fake = FakeElm { cmd -> if (cmd.startsWith("AT") || (initializing && cmd == "0100")) FakeElm.init(cmd) else ecu(cmd) }
    val elm = fake.elm()
    elm.init()
    initializing = false
    return fake to elm
}

/** Para depois de [n] chamadas (cada chamada = uma verificacao do laco). */
class StopAfter(private val n: Int) : () -> Boolean {
    var calls = 0
    override fun invoke(): Boolean = calls++ < n
}

/** Continua ate a sessao ter [n] linhas (ciclos completos ou interrompidos). */
fun untilRows(s: Session, n: Int): () -> Boolean = { s.rows < n }

/** Relogio de teste: cada leitura do relogio monotonico avanca [stepMs]. */
class StepClock(private val stepMs: Long) : Clock {
    private var t = 0L
    override fun wallMs() = 1_766_000_000_000L + t / 1_000_000
    override fun monoNanos(): Long { t += stepMs * 1_000_000; return t }
}

fun caps(dids: List<String>, pids: Set<Int> = setOf(0x0C, 0x05, 0x0F)) =
    Capabilities("6", pids, dids, emptyMap(), null, "teste")

val FAST = CrankTiming(pidTimeoutMs = 50, didTimeoutMs = 50, silentPollMs = 1, reconnectDelaysMs = listOf(1, 1, 1))

/** Linhas em que a coluna [id] foi lida (status diferente de NOT_SAMPLED). */
fun List<Map<String, String>>.sampled(id: String) = filter { it["${id}_status"] != "NOT_SAMPLED" }
