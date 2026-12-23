package br.carscan

import java.io.File
import java.io.FileInputStream
import java.util.Properties

/** Como terminou um giro do motor de partida, pelo que a central mostrou. */
enum class SpinEnd(val text: String) {
    STARTED("pegou"),
    NOT_STARTED("não pegou"),
    LOST("a central parou de responder durante o giro"),
    INTERRUPTED("a gravação parou no meio do giro"),
}

/** Um giro do motor de partida, reconhecido pelo sincronismo (2016) com a rotacao abaixo da marcha lenta. */
data class Spin(
    val id: String, val startMs: Long, val endMs: Long, val end: SpinEnd,
    /** Tentativa marcada pelo usuario em que o giro aconteceu (null = giro nao marcado). */
    val attempt: String?,
    val rpmMin: Double?, val rpmMax: Double?,
    val minVolts: Double?, val minEcuVolts: Double?,
    /** Valores distintos vistos durante o giro, por DID (ex.: "281C" -> "0"). So sinais lidos com sucesso aparecem. */
    val seen: Map<String, String>,
)

/**
 * Reconhece giros sozinho, com ou sem marcacao. A rotacao sozinha nao serve: com o motor parado a central repete a
 * ultima que leu. Um motor que acabou de ser desligado passa por baixo de 500 rpm ainda sincronizado: nao e giro.
 */
class SpinWatch {
    private var sync: Double? = null
    private var rpm: Double? = null
    private var runningSince: Long? = null
    private var lastRunning: Long? = null
    private var stopping = false
    private var noSyncSince: Long? = null
    private var seq = 0

    private var startMs = 0L
    private var attempt: String? = null
    private var rpmMin: Double? = null
    private var rpmMax: Double? = null
    private var minVolts: Double? = null
    private var minEcuVolts: Double? = null
    private val seen = LinkedHashMap<String, MutableSet<String>>()

    var active = false
        private set

    fun rpm(ms: Long, v: Double?) {
        rpm = v
        val running = v != null && v >= IDLE_RPM && (sync ?: 0.0) != 0.0
        runningSince = if (running) runningSince ?: ms else null
        // mais de 1 s: a rotacao velha de antes da partida pode aparecer numa leitura com o sincronismo novo
        if (runningSince?.let { ms - it >= 1000 } == true) lastRunning = ms
        // so com sincronismo: sem ele a rotacao e a ultima repetida
        if (active && v != null && v > 0 && (sync ?: 0.0) != 0.0) {
            rpmMin = minOf(rpmMin ?: v, v); rpmMax = maxOf(rpmMax ?: v, v)
        }
    }

    fun volts(v: Double) { if (active) minVolts = minOf(minVolts ?: v, v) }
    fun ecuVolts(v: Double) { if (active) minEcuVolts = minOf(minEcuVolts ?: v, v) }

    fun did(ms: Long, did: String, v: Double) {
        if (did == "2016") {
            sync = v
            if (v == 0.0) { noSyncSince = noSyncSince ?: ms; stopping = false } else noSyncSince = null
        }
        if (did == "2005") ecuVolts(v)
        // o 0 lido depois de soltar a chave nao e do giro
        if (active && did in SpinReport.WATCHED && noSyncSince == null) seen.getOrPut(did) { linkedSetOf() }.add(SpinReport.state(did, v))
    }

    /** Atualiza o estado; devolve o giro que acabou de terminar. [silent] = a central parou de responder. */
    fun update(ms: Long, attemptId: String?, silent: Boolean): Spin? {
        val synced = (sync ?: 0.0) != 0.0
        if (!active) {
            if (silent || !synced || (rpm ?: IDLE_RPM) >= IDLE_RPM || stopping) return null
            if (lastRunning?.let { ms - it < 3000 } == true) { stopping = true; return null }
            active = true
            startMs = ms; attempt = attemptId
            rpmMin = rpm?.takeIf { it > 0 }; rpmMax = rpmMin
            minVolts = null; minEcuVolts = null
            seen.clear()
            seen["2016"] = linkedSetOf(SpinReport.state("2016", sync!!))
            return null
        }
        if (attempt == null) attempt = attemptId
        return when {
            silent -> finish(ms, SpinEnd.LOST)
            runningSince?.let { ms - it >= 2000 } == true -> finish(ms, SpinEnd.STARTED)
            noSyncSince?.let { ms - it >= 500 } == true -> finish(noSyncSince!!, SpinEnd.NOT_STARTED)
            else -> null
        }
    }

    fun interrupt(ms: Long): Spin? = if (active) finish(ms, SpinEnd.INTERRUPTED) else null

    private fun finish(ms: Long, end: SpinEnd): Spin {
        active = false
        if (end == SpinEnd.LOST) { sync = null; rpm = null; runningSince = null }
        return Spin("G${++seq}", startMs, ms, end, attempt, rpmMin, rpmMax, minVolts, minEcuVolts,
            seen.mapValues { it.value.sorted().joinToString("/") })
    }

    private companion object { const val IDLE_RPM = 500.0 }
}

/** A ultima partida que pegou nesta central, para comparar com as que falham (arquivo na area privada do app). */
class GoodStart(private val file: File) {
    data class Ref(val date: String, val seen: Map<String, String>, val rpmMin: Double?, val minVolts: Double?, val minEcuVolts: Double?)

    @Synchronized
    fun save(ecu: String, date: String, s: Spin) {
        val p = load()
        val k = "ecu$ecu."
        p.keys.map { it.toString() }.filter { it.startsWith(k) }.forEach { p.remove(it) }
        p[k + "data"] = date
        for ((d, v) in s.seen) p[k + "did." + d] = v
        s.rpmMin?.let { p[k + "rpm"] = it.toString() }
        s.minVolts?.let { p[k + "atrv"] = it.toString() }
        s.minEcuVolts?.let { p[k + "ecuv"] = it.toString() }
        file.parentFile?.mkdirs()
        Session.writeProps(file, p)
    }

    @Synchronized
    fun get(ecu: String): Ref? {
        val p = load()
        val k = "ecu$ecu."
        val date = p.getProperty(k + "data") ?: return null
        fun num(n: String) = p.getProperty(k + n)?.toDoubleOrNull()
        val seen = p.stringPropertyNames().filter { it.startsWith(k + "did.") }.associate { it.removePrefix(k + "did.") to p.getProperty(it) }
        return Ref(date, seen, num("rpm"), num("atrv"), num("ecuv"))
    }

    private fun load() = Properties().apply { if (file.exists()) FileInputStream(file).use { load(it) } }
}

/** Texto de um giro: o que foi visto, o que mudou em relacao a uma partida boa e o proximo teste. Nunca um diagnostico. */
object SpinReport {
    /** Sinais acompanhados num giro. "a confirmar" = nome de bases de outros Renault/Dacia, nao validado nesta central. */
    val WATCHED: Map<String, String> = linkedMapOf(
        "2016" to "sincronismo do virabrequim", "2014" to "sincronismo do comando", "281C" to "sinal da bomba",
        "202D" to "imobilizador (a confirmar)", "2804" to "tempo de injeção (a confirmar)",
    )

    /** Tempo de injecao varia o tempo todo: so interessa se ha ou nao. Os outros sao estados. */
    fun state(did: String, v: Double): String = if (did == "2804") (if (v == 0.0) "zero" else "acima de zero") else Obd.fmt(v)

    private fun v(x: Double) = Obd.fmt(x).replace('.', ',')
    private fun on(s: Spin, did: String): Boolean? = s.seen[did]?.let { t -> t.split("/").any { it != "0" } }

    /** Primeira linha: resumo curto (cabe na tela e na notificacao). */
    fun headline(s: Spin): String {
        val out = mutableListOf<String>()
        val rpm = if (s.rpmMin != null && s.rpmMax != null && s.end != SpinEnd.STARTED) " (${v(s.rpmMin)} a ${v(s.rpmMax)} rpm)" else ""
        out.add("girou$rpm")
        out.add(when { on(s, "2014") == false -> "sincronizou só o virabrequim"; else -> "sincronizou" })
        out.add(when (on(s, "281C")) { null -> "sinal da bomba não lido"; true -> "sinal da bomba ativo"; false -> "sinal da bomba ficou em 0" })
        out.add(s.end.text)
        return "Giro ${s.id}${s.attempt?.let { " ($it)" } ?: ""}, ${v((s.endMs - s.startMs) / 1000.0)} s: ${out.joinToString(", ")}."
    }

    fun lines(s: Spin, ref: GoodStart.Ref?): List<String> {
        val out = mutableListOf(headline(s))
        val volts = listOfNotNull(s.minVolts?.let { "${v(it)} V no conector OBD" }, s.minEcuVolts?.let { "${v(it)} V informados pela central" })
        if (volts.isNotEmpty()) out.add("  Menor tensão lida no giro: ${volts.joinToString("; ")}.")
        if (s.end != SpinEnd.NOT_STARTED && s.end != SpinEnd.LOST) return out
        out.add(compare(s, ref))
        out.add("  Próximo teste, com a falha presente: ${nextTest(s, ref)}")
        out.add("  Isto é o que a central mostrou, não um diagnóstico: o significado exato destes sinais não está confirmado para esta central.")
        return out
    }

    private fun compare(s: Spin, ref: GoodStart.Ref?): String {
        if (ref == null) return "  Ainda não há partida boa gravada para comparar: a próxima que pegar vira a referência."
        val diff = mutableListOf<String>()
        val same = mutableListOf<String>()
        for ((did, name) in WATCHED) {
            val a = ref.seen[did] ?: continue
            val b = s.seen[did] ?: continue
            if (a == b) same.add(name) else diff.add("$name era $a, agora $b")
        }
        fun drop(name: String, good: Double?, now: Double?) {
            if (good != null && now != null && good - now >= 1.0) diff.add("$name caiu a ${v(now)} V (na boa, ${v(good)} V)")
        }
        drop("tensão no conector", ref.minVolts, s.minVolts)
        drop("tensão da central", ref.minEcuVolts, s.minEcuVolts)
        val date = ref.date.take(16).replace('T', ' ')
        return "  Comparado com a partida boa de $date: " +
            (if (diff.isEmpty()) "nenhuma diferença nos sinais lidos" else diff.joinToString("; ")) +
            (if (same.isEmpty()) "" else ". Igual: ${same.joinToString(", ")}") + "."
    }

    private fun nextTest(s: Spin, ref: GoodStart.Ref?): String {
        val immo = ref?.seen?.get("202D")?.let { a -> s.seen["202D"]?.let { it != a } } ?: false
        val parts = mutableListOf<String>()
        if (s.end == SpinEnd.LOST) parts.add("medir alimentação e aterramento da central com o arranque girando (ela parou de responder).")
        else if (on(s, "2014") == false) parts.add("conferir com osciloscópio os sinais de rotação e de fase, e o sincronismo mecânico.")
        else when (on(s, "281C")) {
            false -> parts.add("medir a tensão na bomba e no relé, e a alimentação e o aterramento da central, com o arranque girando; ver se há centelha e pulso nos injetores.")
            true -> parts.add("medir a pressão de combustível; ver se há centelha e pulso nos injetores.")
            null -> parts.add("ver se há centelha, pulso nos injetores e tensão na bomba com o arranque girando.")
        }
        if (immo) parts.add("O sinal do imobilizador está diferente da partida boa: ler também as falhas da UCH.")
        if ((s.minEcuVolts ?: 99.0) < CrankAnalysis.LOW_VOLTAGE) parts.add("A tensão da central ficou abaixo de ${v(CrankAnalysis.LOW_VOLTAGE)} V: comparar com a medida direto na bateria.")
        return parts.joinToString(" ")
    }
}
