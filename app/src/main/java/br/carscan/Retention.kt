package br.carscan

import java.io.File
import java.util.Properties

/**
 * Limpeza das gravacoes guardadas no app: apaga as mais velhas que [maxDays] e, se ainda passar de
 * [maxBytes], as mais antigas ate caber. Nunca apaga:
 *  - sessoes em [keep] ou ainda gravando (status RECORDING, de qualquer tela ou do servico);
 *  - evidencia importante ainda nao exportada: sessao "protegida" (tentativa que nao pegou ou inconclusiva,
 *    perda da ECU confirmada, gravacao incompleta ou interrompida).
 * Se essas sessoes sozinhas passarem do limite, o resultado avisa em vez de apagar.
 * Copias ja exportadas para Downloads nao sao tocadas.
 */
object Retention {
    data class Result(val deleted: List<String>, val keptBytes: Long, val protectedKept: List<String> = emptyList()) {
        /** O limite de espaco nao foi atingido porque o que sobrou e protegido ou esta gravando. */
        var overLimit: Boolean = false
            internal set
    }

    fun size(dir: File): Long = dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }

    private fun props(dir: File): Properties? {
        val f = File(dir, "sessao.properties")
        if (!f.exists()) return null
        return runCatching { Properties().apply { f.inputStream().use { load(it) } } }.getOrNull()
    }

    /** Motivo para nao apagar, ou null se pode apagar. */
    fun keepReason(dir: File): String? {
        val p = props(dir) ?: return null
        val status = p.getProperty("status")
        if (status == Session.STATUS_RECORDING) return "gravando"
        if (p.getProperty("exported") != null) return null
        p.getProperty("protegida")?.let { return it }
        if (status == Session.STATUS_INCOMPLETE) return "incompleta, não exportada"
        return null
    }

    fun prune(root: File, maxDays: Int, maxBytes: Long, nowMs: Long = System.currentTimeMillis(), keep: Set<File> = emptySet()): Result {
        val keepPaths = keep.map { it.absolutePath }.toSet()
        val all = (root.listFiles()?.filter { it.isDirectory } ?: emptyList())
        val held = all.filter { it.absolutePath in keepPaths || keepReason(it) != null }
        val dirs = (all - held.toSet()).sortedBy { it.lastModifiedDeep() }
        val deleted = mutableListOf<String>()
        val limitMs = maxDays * 24L * 3600 * 1000
        val remaining = mutableListOf<File>()
        for (d in dirs) {
            if (nowMs - d.lastModifiedDeep() > limitMs) { if (d.deleteRecursively()) deleted.add(d.name) }
            else remaining.add(d)
        }
        var total = remaining.sumOf { size(it) } + held.sumOf { size(it) }
        for (d in remaining) {
            if (total <= maxBytes) break
            val s = size(d)
            if (d.deleteRecursively()) { deleted.add(d.name); total -= s }
        }
        return Result(deleted, total, held.filter { it.absolutePath !in keepPaths }.map { it.name }).also { it.overLimit = total > maxBytes }
    }

    private fun File.lastModifiedDeep(): Long =
        walkBottomUp().filter { it.isFile }.maxOfOrNull { it.lastModified() } ?: lastModified()
}
