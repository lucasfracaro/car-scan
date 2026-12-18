package br.carscan

/** Uma leitura de RPM com o momento e a tentativa de partida em que ocorreu. */
data class RpmPoint(val ms: Long, val attempt: String?, val status: QueryStatus, val rpm: Double?)

/** Uma leitura de tensao do adaptador (ATRV). */
data class VoltPoint(val ms: Long, val attempt: String?, val volts: Double)

/** Valor de um sinal Renault ao longo do tempo (sincronismo, contador de perdas). */
data class SigPoint(val ms: Long, val attempt: String?, val value: Double)

data class CrankReport(
    val cycles: Int,
    val endReason: String,
    val complete: Boolean,
    val rpm: List<RpmPoint>,
    val volts: List<VoltPoint>,
    val syncStates: Map<String, List<SigPoint>>,
    val lossCounter: List<SigPoint>,
    val attempts: List<String>,
) {
    fun summary(): List<String> = CrankAnalysis.summarize(this)
}

/**
 * Modo Partida: le RPM, tensao, temperaturas e os DIDs Renault em ciclo, gravando tudo em disco a cada
 * ciclo. Somente leitura: nao envia nenhum comando de atuador, escrita ou apagamento de falhas.
 */
class CrankCapture(
    private val elm: Elm327,
    private val session: Session,
    private val dids: List<String>,
    private val pidTimeoutMs: Long = 1000,
    private val didTimeoutMs: Long = 1500,
) {
    companion object {
        val BASE_COLUMNS = listOf(
            Column("tensao_adaptador", "Tensão adaptador ATRV", "V"),
            Column("rpm", "Rotação", "rpm"),
            Column("temp_agua", "Temp. água", "°C"),
            Column("temp_ar", "Temp. ar", "°C"),
        )
        private val PIDS = listOf(0x0C to "rpm", 0x05 to "temp_agua", 0x0F to "temp_ar")

        fun sigId(sig: RSig) = "did_${sig.did}_${sig.bix}_${sig.len}"

        fun columns(dids: List<String>): List<Column> =
            BASE_COLUMNS + dids.flatMap { d -> RenaultDuster.BY_DID[d].orEmpty().map { Column(sigId(it), it.name, it.unit) } }

        /**
         * Testa quais DIDs de partida respondem (antes de comecar a gravar). Devolve o resultado de cada
         * um, para que o motivo de quem nao respondeu fique registrado na sessao.
         */
        fun discover(elm: Elm327, timeoutMs: Long = 1500): List<DidResult> {
            if (!elm.isCan) return emptyList()
            Obd.selectRenault(elm)
            val out = mutableListOf<DidResult>()
            for (did in RenaultDuster.CRANK_DIDS) {
                val r = Obd.queryRenault(elm, did, timeoutMs)
                out.add(r)
                if (r.status == QueryStatus.TRANSPORT_ERROR) break
            }
            return out
        }

        fun logDiscovery(session: Session, results: List<DidResult>) {
            for (r in results) session.event("DISCOVERY", "22${r.did} ${r.status}${r.query.error?.let { " ($it)" } ?: ""}")
        }
    }

    private class TransportLost(msg: String) : Exception(msg)

    /**
     * Grava ate [isRunning] ficar falso ou o Bluetooth cair. Sempre fecha a sessao (finally),
     * inclusive em erro, preservando o que ja foi gravado.
     */
    fun run(isRunning: () -> Boolean, onCycle: (String) -> Unit = {}): CrankReport {
        val rpm = mutableListOf<RpmPoint>()
        val volts = mutableListOf<VoltPoint>()
        val sync = LinkedHashMap<String, MutableList<SigPoint>>()
        val loss = mutableListOf<SigPoint>()
        val attempts = linkedSetOf<String>()
        var cycles = 0
        var ecuOk: Boolean? = null
        var endReason = "parado pelo usuário"
        var complete = true
        try {
            while (isRunning()) {
                val wall = session.wallMs()
                val cycleMs = session.elapsedMs()
                val cells = LinkedHashMap<String, Cell>()
                val line = StringBuilder()
                val ecuStatuses = mutableListOf<QueryStatus>()
                try {
                    fun put(id: String, unit: String, q: QueryResult, value: Any?) {
                        session.sample(id, unit, q.status, value, q)
                        cells[id] = Cell(value, q.status)
                        session.attemptId?.let { attempts.add(it) }
                        if (q.status == QueryStatus.TRANSPORT_ERROR) throw TransportLost(q.error ?: "Bluetooth")
                    }
                    val (vq, v) = elm.adapterVoltage()
                    put("tensao_adaptador", "V", vq, v)
                    if (v != null) volts.add(VoltPoint(session.elapsedMs(), session.attemptId, v))
                    line.append("bat ${v?.let(Obd::fmt) ?: vq.status.name}V")
                    for ((pid, id) in PIDS) {
                        if (!isRunning()) break
                        val r = Obd.queryPid(elm, pid, timeoutMs = pidTimeoutMs)
                        val value = r.reading?.value
                        put(id, r.reading?.unit ?: "", r.query, value)
                        ecuStatuses.add(r.status)
                        if (id == "rpm") rpm.add(RpmPoint(session.elapsedMs(), session.attemptId, r.status, (value as? Number)?.toDouble()))
                        line.append("  $id ${value?.let(Obd::fmt) ?: r.status.name}")
                    }
                    for (did in dids) {
                        if (!isRunning()) break
                        val r = Obd.queryRenault(elm, did, didTimeoutMs)
                        ecuStatuses.add(r.status)
                        for (sig in RenaultDuster.BY_DID[did].orEmpty()) {
                            val st = r.statusOf(sig)
                            val x = r.values[sig]
                            session.sample(sigId(sig), sig.unit, st, x, r.query)
                            cells[sigId(sig)] = Cell(x, st)
                            line.append("\n   ${sig.name}: ${x?.let(Obd::fmt) ?: st.name} ${if (x != null) sig.unit else ""}")
                            if (x != null) {
                                val p = SigPoint(session.elapsedMs(), session.attemptId, x)
                                if (did == "2016" || did == "2014") sync.getOrPut(sig.name) { mutableListOf() }.add(p)
                                if (did == "2162") loss.add(p)
                            }
                        }
                        if (r.status == QueryStatus.TRANSPORT_ERROR) throw TransportLost(r.query.error ?: "Bluetooth")
                    }
                } finally {
                    // linha sempre completa e alinhada, mesmo se o ciclo foi interrompido
                    session.row(cells, wall, cycleMs)
                    cycles++
                }
                val nowOk = ecuStatuses.any { it == QueryStatus.OK }
                if (ecuStatuses.isNotEmpty() && nowOk != ecuOk) {
                    if (!nowOk) session.event("ECU_NO_RESPONSE", ecuStatuses.groupingBy { it }.eachCount().toString())
                    else if (ecuOk == false) session.event("ECU_RESPONDING", "")
                    ecuOk = nowOk
                }
                onCycle(Csv.iso(wall).substring(11, 23) + (session.attemptId?.let { " [$it]" } ?: "") + "  " + line)
            }
        } catch (e: TransportLost) {
            endReason = "conexão Bluetooth perdida: ${e.message}"
            complete = false
            session.event("DISCONNECT", e.message ?: "")
        } catch (e: Exception) {
            endReason = "erro: ${e.message ?: e.javaClass.simpleName}"
            complete = false
            session.event("ERROR", e.toString())
        } finally {
            session.close(endReason, complete)
        }
        return CrankReport(cycles, endReason, complete, rpm, volts, sync, loss, attempts.toList())
    }
}

/**
 * Interpretacao prudente do modo Partida. So fala de rotacao dentro de uma tentativa marcada pelo usuario,
 * separa "sem resposta" de "RPM valida zero" e nunca afirma defeito de peca: aponta o que medir.
 */
object CrankAnalysis {
    const val LOW_VOLTAGE = 9.6

    fun summarize(r: CrankReport): List<String> {
        val out = mutableListOf<String>()
        val okRpm = r.rpm.filter { it.status == QueryStatus.OK && it.rpm != null }
        out.add("Resumo: ${r.cycles} ciclos, ${okRpm.size} de ${r.rpm.size} leituras de RPM válidas. Fim: ${r.endReason}.")
        if (!r.complete) out.add("Gravação incompleta: os dados até a interrupção foram salvos.")

        if (r.attempts.isEmpty()) {
            out.add("Nenhuma tentativa de partida foi marcada (botão \"Marcar giro\"). " +
                "Sem essa marcação o app não tira conclusão sobre rotação; os dados ficam só como registro.")
        }
        for (a in r.attempts) out.addAll(attempt(a, r))

        if (r.volts.isNotEmpty()) {
            val minV = r.volts.minOf { it.volts }
            out.add("Tensão mínima lida pelo adaptador (ATRV): ${Obd.fmt(minV)} V. É amostrada; o mínimo real pode ter sido menor.")
            if (minV < LOW_VOLTAGE) out.add("Ficou abaixo de ${Obd.fmt(LOW_VOLTAGE)} V (referência genérica, não especificação da ECU): " +
                "vale medir a queda de tensão na bateria, cabos e massas durante a partida.")
        }
        for ((name, pts) in r.syncStates) {
            out.add("$name: valores vistos ${pts.map { Obd.fmt(it.value) }.distinct().joinToString(", ")} " +
                "(significado dos estados não confirmado para esta ECU; comparar com uma partida boa).")
        }
        if (r.lossCounter.size >= 2) {
            val vals = r.lossCounter.map { it.value }
            val first = vals.first(); val last = vals.last()
            val decreased = vals.zipWithNext().any { (a, b) -> b < a }
            when {
                decreased -> out.add("O contador de perdas de sincronismo diminuiu (${vals.joinToString(" -> ") { Obd.fmt(it) }}): " +
                    "possível reinício da ECU ou estouro do contador. Não dá para concluir perda de sinal.")
                last > first -> out.add("O contador de perdas de sincronismo mudou de ${Obd.fmt(first)} para ${Obd.fmt(last)}. " +
                    "Pode indicar perda de sincronismo, mas o significado exato não foi confirmado para esta ECU; " +
                    "confirme com osciloscópio no sensor de rotação (CKP) e de fase (CMP).")
            }
        }
        return out
    }

    private fun attempt(id: String, r: CrankReport): List<String> {
        val pts = r.rpm.filter { it.attempt == id }
        val ok = pts.filter { it.status == QueryStatus.OK && it.rpm != null }
        val out = mutableListOf<String>()
        if (pts.isEmpty()) return listOf("Tentativa $id: nenhuma leitura de RPM durante a marcação.")
        if (ok.isEmpty()) {
            val why = pts.groupingBy { it.status }.eachCount().entries.joinToString(", ") { "${it.key} x${it.value}" }
            out.add("Tentativa $id: RPM indisponível ($why). Isso NÃO é RPM zero: a ECU não respondeu ou a resposta foi inválida. " +
                "Verificar primeiro a comunicação (adaptador, alimentação e massa da ECU) antes de suspeitar de sensores.")
            return out
        }
        val maxGap = ok.map { it.ms }.zipWithNext().maxOfOrNull { (a, b) -> b - a }
        val coverage = "${ok.size} de ${pts.size} leituras válidas" + (maxGap?.let { ", maior intervalo entre elas $it ms" } ?: "")
        val max = ok.maxOf { it.rpm!! }
        if (max == 0.0) {
            out.add("Tentativa $id: RPM válida igual a 0 durante o giro marcado ($coverage). " +
                "É um indício de que a ECU não percebeu rotação, não uma prova de defeito: confirmar com osciloscópio " +
                "no sensor de rotação (CKP), chicote e conector durante a falha antes de trocar peças.")
        } else {
            out.add("Tentativa $id: a ECU informou rotação (máximo ${Obd.fmt(max)} rpm; $coverage). " +
                "Isso mostra que algum giro foi percebido, mas não comprova sinal de rotação íntegro em toda a janela " +
                "nem sincronismo correto. Comparar com uma partida boa gravada nas mesmas condições.")
        }
        val bad = pts.size - ok.size
        if (bad > 0) out.add("  $bad leitura(s) de RPM sem resposta válida na tentativa $id: " +
            pts.filter { it.status != QueryStatus.OK }.groupingBy { it.status }.eachCount().entries.joinToString(", ") { "${it.key} x${it.value}" })
        return out
    }
}
