package br.carscan

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Properties

/** O que a central respondeu na preparacao: PIDs padrao suportados e DIDs Renault que deram resposta positiva. */
data class Capabilities(
    val protocol: String,
    val pids: Set<Int>,
    val dids: List<String>,
    /** Motivo de cada DID que nao respondeu (ex.: "NO_DATA", "NEGATIVE_RESPONSE NRC 0x31"). */
    val failed: Map<String, String>,
    val vin: String?,
    val savedAt: String,
)

/**
 * Descoberta separada do inicio da gravacao (BUG-04): roda uma vez (de preferencia com o carro
 * funcionando), fica guardada por protocolo e o modo Partida comeca sem esperar DIDs lentos.
 */
object Discovery {
    /** PIDs padrao de interesse na partida (0x0C sempre e lido, mesmo sem bitmap). */
    val CRANK_PIDS = listOf(0x0C, 0x42, 0x05, 0x0F)

    /** Candidatos Renault de partida, em ordem de prioridade. */
    val CRANK_DIDS = listOf("2016", "2014", "2161", "2162", "2005", "200E", "2010", "281C", "2021", "2022", "2008", "FD8B")

    /**
     * Testa os PIDs e DIDs da partida. [timeoutMs] por DID fica curto para um DID sem resposta nao travar
     * a preparacao; [budgetMs] limita o tempo total (os DIDs que sobrarem ficam como "NAO_TESTADO").
     */
    fun run(elm: Elm327, timeoutMs: Long = 400, budgetMs: Long = 8000, readVin: Boolean = false,
            now: () -> Long = System::currentTimeMillis): Capabilities {
        val start = now()
        val pids = Obd.supportedPids(elm).toSet()
        val vin = if (readVin) runCatching { Obd.readVin(elm) }.getOrNull() else null
        val ok = mutableListOf<String>()
        val failed = LinkedHashMap<String, String>()
        if (elm.isCan) {
            if (!Obd.selectRenault(elm)) failed["ATSH/ATCRA"] = "adaptador não confirmou o cabeçalho"
            for (did in CRANK_DIDS) {
                if (now() - start > budgetMs) { failed[did] = "NAO_TESTADO"; continue }
                val r = Obd.queryRenault(elm, did, timeoutMs)
                if (r.status == QueryStatus.TRANSPORT_ERROR) throw java.io.IOException(r.query.error ?: "Bluetooth")
                if (r.status == QueryStatus.OK) ok.add(did)
                else failed[did] = r.status.name + (r.query.error?.let { " $it" } ?: "")
            }
        }
        return Capabilities(elm.protocol, pids, ok, failed, vin, Csv.iso(now()))
    }
}

/** Guarda as capacidades descobertas por protocolo, num arquivo da area privada do app. */
class DiscoveryCache(private val file: File) {

    fun save(c: Capabilities) {
        val p = load()
        val k = "p${c.protocol}."
        p[k + "pids"] = c.pids.sorted().joinToString(",") { "%02X".format(it) }
        p[k + "dids"] = c.dids.joinToString(",")
        p[k + "failed"] = c.failed.entries.joinToString(";") { "${it.key}=${it.value}" }
        p[k + "vin"] = c.vin ?: ""
        p[k + "saved"] = c.savedAt
        file.parentFile?.mkdirs()
        FileOutputStream(file).use { p.store(it, "Car Scan - capacidades da central") }
    }

    fun get(protocol: String): Capabilities? {
        val p = load()
        val k = "p$protocol."
        val saved = p.getProperty(k + "saved") ?: return null
        fun list(key: String) = p.getProperty(k + key, "").split(",").filter { it.isNotBlank() }
        return Capabilities(
            protocol,
            list("pids").map { it.toInt(16) }.toSet(),
            list("dids"),
            p.getProperty(k + "failed", "").split(";").filter { it.contains("=") }
                .associate { it.substringBefore("=") to it.substringAfter("=") },
            p.getProperty(k + "vin")?.ifBlank { null },
            saved,
        )
    }

    private fun load() = Properties().apply { if (file.exists()) FileInputStream(file).use { load(it) } }
}
