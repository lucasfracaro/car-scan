package br.carscan

import java.io.File
import java.io.FileInputStream
import java.util.Properties

/** O que a central respondeu na preparacao: PIDs padrao suportados e DIDs Renault que deram resposta valida. */
data class Capabilities(
    val protocol: String,
    val pids: Set<Int>,
    val dids: List<String>,
    /** Motivo de cada DID que nao respondeu (ex.: "NO_DATA", "NEGATIVE_RESPONSE NRC 0x31", "NAO_TESTADO"). */
    val failed: Map<String, String>,
    val vin: String?,
    val savedAt: String,
    /** Versao do catalogo de sinais usada na descoberta; muda quando o app ganha/perde DIDs. */
    val catalog: String = Discovery.CATALOG,
    /** A descoberta acabou antes de testar tudo (prazo estourado ou Bluetooth caiu). */
    val aborted: Boolean = false,
    /** Assinatura da central (resposta ao 0100): capacidades de outra ECU nao sao reaproveitadas. */
    val ecu: String = "",
) {
    companion object {
        /** Perfil minimo: so rotacao e tensao do adaptador, sem descoberta (captura armada na hora). */
        fun minimal(protocol: String) = Capabilities(protocol, setOf(0x0C), emptyList(), emptyMap(), null, "", aborted = true)
    }
}

/**
 * Descoberta separada do inicio da gravacao (BUG-04): roda com o carro funcionando, fica guardada e o modo
 * Partida comeca sem esperar DIDs lentos. Tem prazo total: nenhum passo passa de [budgetMs].
 */
object Discovery {
    /** PIDs padrao de interesse na partida (0x0C sempre e lido, mesmo sem bitmap). */
    val CRANK_PIDS = listOf(0x0C, 0x42, 0x05, 0x0F)

    /** Candidatos Renault de partida, em ordem de prioridade. */
    val CRANK_DIDS = listOf("2016", "2014", "2161", "2162", "2005", "200E", "2010", "281C", "2021", "2022", "2008", "FD8B",
        "202D", "2804", "2048", "2862", "2882")

    /** Identifica o catalogo inteiro (DIDs, posicao, escala e unidade), para invalidar caches velhos. */
    val CATALOG: String = "v2-" + Integer.toHexString((CRANK_DIDS.joinToString(",") + "|" +
        RenaultDuster.SIGNALS.joinToString(";") { "${it.did},${it.bix},${it.len},${it.mul},${it.div},${it.add},${it.sign},${it.unit}" }).hashCode())

    /**
     * Testa os PIDs e DIDs. [full] = todos os DIDs do catalogo (varredura completa, para a gravacao automatica).
     * Cada pedido usa o menor entre [timeoutMs] e o tempo que resta; o que sobrar fica "NAO_TESTADO".
     * [keepGoing] falso (PARAR) tambem interrompe e marca como abortada.
     * Um DID so entra se a resposta trouxer todos os bytes dos seus sinais.
     */
    fun run(elm: Elm327, timeoutMs: Long = 400, budgetMs: Long = 8000, readVin: Boolean = false, full: Boolean = false,
            nanoTime: () -> Long = System::nanoTime, keepGoing: () -> Boolean = { true }): Capabilities {
        val deadline = nanoTime() + budgetMs * 1_000_000
        fun left() = (deadline - nanoTime()) / 1_000_000
        fun t() = minOf(timeoutMs, left()).coerceAtLeast(1)
        var aborted = false
        val pids = Obd.supportedPids(elm, timeoutMs = timeoutMs, deadline = deadline, nanoTime = nanoTime).toMutableSet()
        // 0142 e o canal de tensao da ECU: testa direto uma vez se o bitmap nao anunciou
        if (0x42 !in pids && left() > 0) {
            val r = Obd.queryPid(elm, 0x42, timeoutMs = t())
            if (r.status == QueryStatus.TRANSPORT_ERROR) throw java.io.IOException(r.query.error ?: "Bluetooth")
            if (r.status == QueryStatus.OK) pids.add(0x42)
        }
        val vin = if (readVin && left() > 300) runCatching { Obd.readVin(elm, t()) }.getOrNull() else null
        val ok = mutableListOf<String>()
        val failed = LinkedHashMap<String, String>()
        if (elm.isCan11) {
            val candidates = if (full) (CRANK_DIDS + RenaultDuster.BY_DID.keys.sorted()).distinct() else CRANK_DIDS
            if (left() <= 0) {
                candidates.forEach { failed[it] = "NAO_TESTADO" }; aborted = true
            } else if (!Obd.selectRenault(elm)) failed["ATSH/ATCRA"] = "adaptador não confirmou o cabeçalho"
            for (did in candidates) {
                if (did in failed) continue
                if (left() <= 0 || !keepGoing()) { failed[did] = "NAO_TESTADO"; aborted = true; continue }
                val r = Obd.queryRenault(elm, did, t())
                if (r.status == QueryStatus.TRANSPORT_ERROR) throw java.io.IOException(r.query.error ?: "Bluetooth")
                val sigs = RenaultDuster.BY_DID[did].orEmpty()
                when {
                    r.status == QueryStatus.OK && sigs.all { it in r.values } -> ok.add(did)
                    r.status == QueryStatus.OK -> failed[did] = "PARSE_ERROR resposta curta (${r.query.raw})"
                    else -> failed[did] = r.status.name + (r.query.error?.let { " $it" } ?: "")
                }
            }
        } else if (elm.isCan) {
            failed["DIDs"] = "protocolo ${elm.protocol} não é CAN 11 bits: sinais Renault 7E0/7E8 indisponíveis"
        }
        return Capabilities(elm.protocol, pids, ok, failed, vin, Csv.iso(System.currentTimeMillis()), CATALOG, aborted, elm.ecuSignature)
    }
}

/**
 * Guarda as capacidades por protocolo e por tipo ("partida" ou "completo"), num arquivo da area privada do app.
 * Um resultado abortado ou com menos sinais nao apaga o ultimo resultado bom: fica guardado a parte.
 */
class DiscoveryCache(private val file: File) {

    private fun prefix(protocol: String, slot: String) = if (slot == SLOT_CRANK) "p$protocol." else "p$protocol.$slot."

    /**
     * Salva. Devolve false se o resultado foi guardado so como "ultima tentativa": o atual e da mesma central e o
     * novo nao terminou ou nao contem todos os sinais do atual (nunca troca um conjunto bom por outro diferente).
     */
    fun save(c: Capabilities, slot: String = SLOT_CRANK, force: Boolean = false): Boolean {
        val current = get(c.protocol, slot)
        val sameEcu = current != null && (current.ecu.isEmpty() || c.ecu.isEmpty() || current.ecu == c.ecu)
        val worse = current != null && sameEcu && current.catalog == c.catalog &&
            (c.aborted || !c.dids.containsAll(current.dids) || !c.pids.containsAll(current.pids))
        val p = load()
        val k = if (worse && !force) prefix(c.protocol, slot) + "last." else prefix(c.protocol, slot)
        p[k + "pids"] = c.pids.sorted().joinToString(",") { "%02X".format(it) }
        p[k + "dids"] = c.dids.joinToString(",")
        p[k + "failed"] = c.failed.entries.joinToString(";") { "${it.key}=${it.value.replace(";", ",")}" }
        p[k + "vin"] = c.vin ?: ""
        p[k + "saved"] = c.savedAt
        p[k + "catalog"] = c.catalog
        p[k + "aborted"] = c.aborted.toString()
        p[k + "ecu"] = c.ecu
        file.parentFile?.mkdirs()
        Session.writeProps(file, p)
        return !(worse && !force)
    }

    /**
     * Ultimo resultado bom; null se nao houver, se for de outro catalogo de sinais ou de outra central
     * ([ecu] = assinatura atual, quando conhecida).
     */
    fun get(protocol: String, slot: String = SLOT_CRANK, ecu: String = ""): Capabilities? {
        val p = load()
        val k = prefix(protocol, slot)
        val saved = p.getProperty(k + "saved") ?: return null
        val catalog = p.getProperty(k + "catalog") ?: ""
        if (catalog != Discovery.CATALOG) return null
        fun list(key: String) = p.getProperty(k + key, "").split(",").filter { it.isNotBlank() }
        return Capabilities(
            protocol,
            list("pids").map { it.toInt(16) }.toSet(),
            list("dids"),
            p.getProperty(k + "failed", "").split(";").filter { it.contains("=") }
                .associate { it.substringBefore("=") to it.substringAfter("=") },
            p.getProperty(k + "vin")?.ifBlank { null },
            saved,
            catalog,
            p.getProperty(k + "aborted") == "true",
            p.getProperty(k + "ecu", ""),
        ).takeIf { ecu.isEmpty() || it.ecu.isEmpty() || it.ecu == ecu }
    }

    private fun load() = Properties().apply { if (file.exists()) FileInputStream(file).use { load(it) } }

    companion object {
        const val SLOT_CRANK = "partida"
        const val SLOT_FULL = "completo"
    }
}
