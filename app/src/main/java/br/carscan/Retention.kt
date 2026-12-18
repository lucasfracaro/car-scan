package br.carscan

import java.io.File

/**
 * Limpeza das gravacoes guardadas no app: apaga as mais velhas que [maxDays] e, se ainda passar de
 * [maxBytes], as mais antigas ate caber. Nunca apaga as sessoes em [keep] (ex.: a que esta gravando).
 * Copias ja exportadas para Downloads nao sao tocadas.
 */
object Retention {
    data class Result(val deleted: List<String>, val keptBytes: Long)

    fun size(dir: File): Long = dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }

    fun prune(root: File, maxDays: Int, maxBytes: Long, nowMs: Long = System.currentTimeMillis(), keep: Set<File> = emptySet()): Result {
        val keepPaths = keep.map { it.absolutePath }.toSet()
        val dirs = (root.listFiles()?.filter { it.isDirectory } ?: emptyList())
            .filter { it.absolutePath !in keepPaths }
            .sortedBy { it.lastModifiedDeep() }
        val deleted = mutableListOf<String>()
        val limitMs = maxDays * 24L * 3600 * 1000
        val remaining = mutableListOf<File>()
        for (d in dirs) {
            if (nowMs - d.lastModifiedDeep() > limitMs) { if (d.deleteRecursively()) deleted.add(d.name) }
            else remaining.add(d)
        }
        var total = remaining.sumOf { size(it) } + keep.filter { it.exists() }.sumOf { size(it) }
        for (d in remaining) {
            if (total <= maxBytes) break
            val s = size(d)
            if (d.deleteRecursively()) { deleted.add(d.name); total -= s }
        }
        return Result(deleted, total)
    }

    private fun File.lastModifiedDeep(): Long =
        walkBottomUp().filter { it.isFile }.maxOfOrNull { it.lastModified() } ?: lastModified()
}
