package br.carscan

/** Uma leitura de RPM com o momento e a tentativa de partida em que ocorreu. */
data class RpmPoint(val ms: Long, val attempt: String?, val status: QueryStatus, val rpm: Double?)

/** Uma leitura de tensao (ATRV do adaptador ou 0142 da ECU). */
data class VoltPoint(val ms: Long, val attempt: String?, val volts: Double)

/** Valor de um sinal Renault ao longo do tempo (sincronismo, contador de perdas). */
data class SigPoint(val ms: Long, val attempt: String?, val value: Double)

/** Periodo em que a ECU deixou de responder ao 010C. [attempts] = tentativas marcadas durante o silencio. */
data class Silence(val startMs: Long, val endMs: Long?, val attempts: Set<String>)

/** Fonte de um canal secundario do perfil de partida. */
data class Channel(val key: String, val periodMs: Long, val pid: Int? = null, val did: String? = null) {
    val isAdapterVoltage get() = pid == null && did == null
}

/**
 * Perfil "Partida rapida" (BUG-04): o 010C e lido em todo ciclo; os demais sinais entram intercalados,
 * um por ciclo, conforme o periodo alvo de cada um (prioridade P0 < P1 < P2).
 */
object CrankProfile {
    val PID_COLUMNS = mapOf(
        0x0C to Column("rpm", "Rotação", "rpm"),
        0x42 to Column("tensao_ecu", "Tensão ECU 0142", "V"),
        0x05 to Column("temp_agua", "Temp. água", "°C"),
        0x0F to Column("temp_ar", "Temp. ar", "°C"),
    )
    val ADAPTER_COLUMN = Column("tensao_adaptador", "Tensão adaptador ATRV", "V")

    /** Periodo alvo em ms por canal secundario. */
    val PERIODS = mapOf(
        "ATRV" to 250L, "0142" to 250L,
        "2016" to 300L, "2014" to 300L,
        "2161" to 500L, "2162" to 500L, "2005" to 500L,
        "200E" to 1000L, "2010" to 1000L, "281C" to 1000L,
        "2021" to 2000L, "2022" to 2000L,
        "0105" to 5000L, "010F" to 5000L,
        "2008" to 10000L, "FD8B" to 10000L,
    )

    fun period(key: String) = PERIODS[key] ?: 2000L

    /** Canais secundarios (tudo menos o 010C), na ordem de prioridade. */
    fun channels(caps: Capabilities): List<Channel> {
        val out = mutableListOf(Channel("ATRV", period("ATRV")))
        for (pid in listOf(0x42, 0x05, 0x0F)) {
            // sem bitmap (central nao informou), tenta as temperaturas; a 0142 so se anunciada
            val supported = pid in caps.pids || (caps.pids.isEmpty() && pid != 0x42)
            if (supported) out.add(Channel("01%02X".format(pid), period("01%02X".format(pid)), pid = pid))
        }
        for (did in caps.dids) out.add(Channel(did, period(did), did = did))
        return out.sortedBy { it.periodMs }
    }

    fun sigId(sig: RSig) = "did_${sig.did}_${sig.bix}_${sig.len}"

    fun columns(caps: Capabilities): List<Column> {
        val chans = channels(caps)
        val cols = mutableListOf(ADAPTER_COLUMN, PID_COLUMNS.getValue(0x0C))
        for (pid in listOf(0x42, 0x05, 0x0F)) if (chans.any { it.pid == pid }) cols.add(PID_COLUMNS.getValue(pid))
        for (did in caps.dids) cols.addAll(RenaultDuster.BY_DID[did].orEmpty().map { Column(sigId(it), it.name, it.unit) })
        return cols
    }
}

data class CrankReport(
    val cycles: Int,
    val durationMs: Long,
    val endReason: String,
    val complete: Boolean,
    val rpm: List<RpmPoint>,
    val volts: List<VoltPoint>,
    val ecuVolts: List<VoltPoint>,
    val syncStates: Map<String, List<SigPoint>>,
    val lossCounter: List<SigPoint>,
    val attempts: List<AttemptWindow>,
    val silences: List<Silence>,
    val reconnects: Int,
    /** Quantas leituras cada canal secundario recebeu. */
    val channelReads: Map<String, Int>,
) {
    fun summary(): List<String> = CrankAnalysis.summarize(this)
}

/** Tempos do modo Partida (ajustaveis nos testes). */
data class CrankTiming(
    val pidTimeoutMs: Long = 1000,
    val didTimeoutMs: Long = 1000,
    /** Respostas invalidas seguidas do 010C para considerar a ECU em silencio. */
    val silentAfter: Int = 3,
    /** Intervalo entre consultas enquanto a ECU esta em silencio (poupa o adaptador e a bateria). */
    val silentPollMs: Long = 500,
    /** Esperas antes de cada tentativa de reconexao do Bluetooth (politica limitada). */
    val reconnectDelaysMs: List<Long> = listOf(1000, 3000, 10000),
    val maxBackoffMs: Long = 30000,
)

/**
 * Modo Partida / vigia: le RPM em todo ciclo e os demais sinais intercalados por prioridade, gravando tudo
 * em disco. Tolera a ECU sumir (chave desligada) e o Bluetooth cair (reconexao limitada).
 * Somente leitura: nao envia comando de atuador, escrita ou apagamento de falhas.
 */
class CrankCapture(
    elm: Elm327,
    private val session: Session,
    private val caps: Capabilities,
    private val timing: CrankTiming = CrankTiming(),
    private val reconnect: (() -> Elm327?)? = null,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    private var elm: Elm327 = elm
    private val channels = CrankProfile.channels(caps)

    private class TransportLost(msg: String) : Exception(msg)

    private class ChannelState(var lastMs: Long? = null, var fails: Int = 0, var reads: Int = 0)

    // resultados
    private val rpm = mutableListOf<RpmPoint>()
    private val volts = mutableListOf<VoltPoint>()
    private val ecuVolts = mutableListOf<VoltPoint>()
    private val sync = LinkedHashMap<String, MutableList<SigPoint>>()
    private val loss = mutableListOf<SigPoint>()
    private val silences = mutableListOf<Silence>()
    private var reconnects = 0

    // vigia da ECU
    private var badInRow = 0
    private var silent = false
    private val flaggedAttempts = mutableSetOf<String>()
    private var lastLoss: Double? = null

    private val state = channels.associate { it.key to ChannelState() }

    private fun effectivePeriod(ch: Channel): Long {
        val s = state.getValue(ch.key)
        if (s.fails < 3) return ch.periodMs
        val factor = 1L shl minOf(s.fails - 2, 8)
        return minOf(ch.periodMs * factor, maxOf(timing.maxBackoffMs, ch.periodMs))
    }

    /** O canal secundario mais atrasado em relacao ao seu periodo, ou null se nenhum venceu. */
    private fun pickDue(now: Long): Channel? {
        var best: Channel? = null
        var bestScore = 1.0
        for (ch in channels) {
            val last = state.getValue(ch.key).lastMs ?: return ch
            val score = (now - last).toDouble() / effectivePeriod(ch)
            if (score >= bestScore) { best = ch; bestScore = score }
        }
        return best
    }

    private fun put(cells: MutableMap<String, Cell>, id: String, unit: String, q: QueryResult, value: Any?) {
        session.sample(id, unit, q.status, value, q)
        cells[id] = Cell(value, q.status)
        if (q.status == QueryStatus.TRANSPORT_ERROR) throw TransportLost(q.error ?: "Bluetooth")
    }

    private fun readChannel(ch: Channel, cells: MutableMap<String, Cell>, line: StringBuilder) {
        val st = state.getValue(ch.key)
        st.lastMs = session.elapsedMs()
        st.reads++
        val status: QueryStatus
        when {
            ch.isAdapterVoltage -> {
                val (q, v) = elm.adapterVoltage()
                status = q.status
                if (v != null) volts.add(VoltPoint(session.elapsedMs(), session.attemptId, v))
                line.append("  bat ${v?.let(Obd::fmt) ?: q.status.name}")
                put(cells, CrankProfile.ADAPTER_COLUMN.id, "V", q, v)
            }
            ch.pid != null -> {
                val col = CrankProfile.PID_COLUMNS.getValue(ch.pid)
                val r = Obd.queryPid(elm, ch.pid, timeoutMs = timing.pidTimeoutMs)
                status = r.status
                val value = (r.reading?.value as? Number)?.toDouble()
                if (ch.pid == 0x42 && value != null) ecuVolts.add(VoltPoint(session.elapsedMs(), session.attemptId, value))
                line.append("  ${col.id} ${value?.let(Obd::fmt) ?: r.status.name}")
                put(cells, col.id, col.unit, r.query, r.reading?.value)
            }
            else -> {
                val did = ch.did!!
                val r = Obd.queryRenault(elm, did, timing.didTimeoutMs)
                status = r.status
                for (sig in RenaultDuster.BY_DID[did].orEmpty()) {
                    val s = r.statusOf(sig)
                    val x = r.values[sig]
                    session.sample(CrankProfile.sigId(sig), sig.unit, s, x, r.query)
                    cells[CrankProfile.sigId(sig)] = Cell(x, s)
                    line.append("\n   ${sig.name}: ${x?.let(Obd::fmt) ?: s.name} ${if (x != null) sig.unit else ""}")
                    if (x == null) continue
                    val p = SigPoint(session.elapsedMs(), session.attemptId, x)
                    if (did == "2016" || did == "2014") sync.getOrPut(sig.name) { mutableListOf() }.add(p)
                    if (did == "2162") {
                        val prev = lastLoss
                        if (prev != null && x != prev) session.event("SYNC_COUNTER_CHANGE",
                            "${Obd.fmt(prev)} -> ${Obd.fmt(x)}" + if (x < prev) " (diminuiu: possível reinício da ECU ou estouro)" else "")
                        lastLoss = x
                        loss.add(p)
                    }
                }
                if (r.status == QueryStatus.TRANSPORT_ERROR) throw TransportLost(r.query.error ?: "Bluetooth")
            }
        }
        if (status == QueryStatus.OK) st.fails = 0 else st.fails++
    }

    /** Atualiza o vigia da ECU a partir do status do 010C (um PID conhecido e suportado). */
    private fun watchEcu(status: QueryStatus) {
        val now = session.elapsedMs()
        if (status == QueryStatus.OK) {
            badInRow = 0
            if (silent) {
                silent = false
                val s = silences.removeAt(silences.lastIndex)
                silences.add(s.copy(endMs = now))
                session.event("ECU_RESPONDING", "voltou a responder após ${now - s.startMs} ms")
            }
            return
        }
        badInRow++
        if (!silent && badInRow >= timing.silentAfter) {
            silent = true
            silences.add(Silence(now, null, emptySet()))
            if (session.attemptId == null) session.event("ECU_SILENT",
                "010C sem resposta $badInRow vezes seguidas ($status); adaptador ativo. Normal com a chave desligada.")
        }
        val a = session.attemptId
        if (silent && a != null) {
            val s = silences.removeAt(silences.lastIndex)
            silences.add(s.copy(attempts = s.attempts + a))
            if (flaggedAttempts.add(a)) lostDuringAttempt(status)
        }
    }

    /** ECU muda durante uma tentativa marcada: registra e confirma com PID conhecido e cabecalho. */
    private fun lostDuringAttempt(status: QueryStatus) {
        session.event("ECU_LOST_DURING_ATTEMPT", "010C sem resposta ($status) com a tentativa marcada (chave ligada)")
        val header = if (elm.isCan && caps.dids.isNotEmpty()) (if (Obd.selectRenault(elm)) "cabeçalho reenviado OK" else "adaptador não confirmou o cabeçalho") else "cabeçalho não alterado"
        val probe = elm.request("0100", timing.pidTimeoutMs)
        if (probe.status == QueryStatus.TRANSPORT_ERROR) throw TransportLost(probe.error ?: "Bluetooth")
        session.event("ECU_PROBE", "0100 ${probe.status} [${probe.raw}]; protocolo ${elm.protocol}; $header")
    }

    private fun cycle(isRunning: () -> Boolean, onCycle: (String) -> Unit) {
        val wall = session.wallMs()
        val ms = session.elapsedMs()
        val cells = LinkedHashMap<String, Cell>()
        val line = StringBuilder()
        try {
            val r = Obd.queryPid(elm, 0x0C, timeoutMs = timing.pidTimeoutMs)
            val v = (r.reading?.value as? Number)?.toDouble()
            put(cells, "rpm", "rpm", r.query, r.reading?.value)
            rpm.add(RpmPoint(session.elapsedMs(), session.attemptId, r.status, v))
            line.append("rpm ${v?.let(Obd::fmt) ?: r.status.name}")
            watchEcu(r.status)
            if (silent) {
                // so confirma que o adaptador continua vivo; o resto espera a ECU voltar
                channels.firstOrNull { it.isAdapterVoltage }?.let { readChannel(it, cells, line) }
                line.append("  (ECU sem resposta)")
            } else if (isRunning()) {
                pickDue(session.elapsedMs())?.let { readChannel(it, cells, line) }
            }
        } finally {
            session.row(cells, wall, ms)
            onCycle(Csv.iso(wall).substring(11, 23) + (session.attemptId?.let { " [$it]" } ?: "") + "  " + line)
        }
        if (silent && isRunning()) sleep(timing.silentPollMs)
    }

    /** Tenta reconectar com esperas crescentes. Devolve true se voltou. */
    private fun tryReconnect(isRunning: () -> Boolean): Boolean {
        val rc = reconnect ?: return false
        for ((i, delay) in timing.reconnectDelaysMs.withIndex()) {
            if (!isRunning()) return false
            sleep(delay)
            session.event("RECONNECT_ATTEMPT", "${i + 1} de ${timing.reconnectDelaysMs.size}")
            val e = runCatching { rc() }.getOrNull() ?: continue
            elm = e
            reconnects++
            badInRow = 0
            if (e.isCan && caps.dids.isNotEmpty()) Obd.selectRenault(e)
            session.event("RECONNECTED", "protocolo ${e.protocol}")
            return true
        }
        return false
    }

    /**
     * Grava ate [isRunning] ficar falso ou a reconexao falhar. Sempre fecha a sessao (finally),
     * inclusive em erro, preservando o que ja foi gravado.
     */
    fun run(isRunning: () -> Boolean, onCycle: (String) -> Unit = {}): CrankReport {
        var cycles = 0
        var endReason = "parado pelo usuário"
        var complete = true
        try {
            while (isRunning()) {
                try {
                    cycle(isRunning, onCycle)
                    cycles++
                } catch (e: TransportLost) {
                    cycles++
                    session.event("DISCONNECT", e.message ?: "")
                    if (!tryReconnect(isRunning)) {
                        if (isRunning()) {
                            endReason = "conexão Bluetooth perdida: ${e.message}"
                            complete = false
                        }
                        break
                    }
                }
            }
        } catch (e: Exception) {
            endReason = "erro: ${e.message ?: e.javaClass.simpleName}"
            complete = false
            session.event("ERROR", e.toString())
        } finally {
            session.close(endReason, complete)
        }
        return CrankReport(cycles, session.elapsedMs(), endReason, complete, rpm, volts, ecuVolts, sync, loss,
            session.attemptWindows(), silences, reconnects, state.mapValues { it.value.reads })
    }
}

/**
 * Interpretacao prudente do modo Partida. So fala de rotacao dentro de uma tentativa marcada pelo usuario,
 * separa "sem resposta" de "RPM valida zero" e nunca afirma defeito de peca: aponta o que medir.
 */
object CrankAnalysis {
    const val LOW_VOLTAGE = 9.6
    /** Abaixo disso, uma partida curta pode passar entre duas leituras de RPM. */
    const val MIN_RPM_RATE = 2.0

    private fun counts(pts: List<RpmPoint>) =
        pts.filter { it.status != QueryStatus.OK }.groupingBy { it.status }.eachCount().entries.joinToString(", ") { "${it.key} x${it.value}" }

    fun summarize(r: CrankReport): List<String> {
        val out = mutableListOf<String>()
        val okRpm = r.rpm.filter { it.status == QueryStatus.OK && it.rpm != null }
        val secs = r.durationMs / 1000.0
        val rate = if (secs > 0) okRpm.size / secs else 0.0
        val gap = okRpm.map { it.ms }.zipWithNext().maxOfOrNull { (a, b) -> b - a }
        out.add("Resumo: ${r.cycles} ciclos em ${Obd.fmt(secs)} s, ${okRpm.size} de ${r.rpm.size} leituras de RPM válidas " +
            "(${Obd.fmt(rate)} por segundo${gap?.let { ", maior intervalo $it ms" } ?: ""}). Fim: ${r.endReason}.")
        if (!r.complete) out.add("Gravação incompleta: os dados até a interrupção foram salvos.")
        if (r.reconnects > 0) out.add("O Bluetooth caiu e reconectou ${r.reconnects} vez(es); veja eventos.csv.")

        if (r.attempts.isEmpty()) {
            out.add("Nenhuma tentativa de partida foi marcada (botão \"Marcar giro\"). " +
                "Sem essa marcação o app não tira conclusão sobre rotação; os dados ficam só como registro.")
        }
        for (a in r.attempts) out.addAll(attempt(a, r))

        val outside = r.silences.filter { it.attempts.isEmpty() }
        if (outside.isNotEmpty()) {
            val total = outside.sumOf { (it.endMs ?: r.durationMs) - it.startMs } / 1000.0
            out.add("A ECU ficou sem responder ${outside.size} vez(es) fora das tentativas (${Obd.fmt(total)} s no total), " +
                "com o adaptador ativo. Isso é normal com a chave desligada (ciclo de chave) e não indica defeito.")
        }
        r.volts.minByOrNull { it.volts }?.let { m ->
            out.add("Tensão mínima lida pelo adaptador (ATRV): ${Obd.fmt(m.volts)} V. É amostrada; o mínimo real pode ter sido menor.")
            if (m.volts < LOW_VOLTAGE) out.add("Ficou abaixo de ${Obd.fmt(LOW_VOLTAGE)} V (referência genérica, não especificação da ECU): " +
                "vale medir a queda de tensão na bateria, cabos e massas durante a partida.")
        }
        r.ecuVolts.minByOrNull { it.volts }?.let { m ->
            out.add("Tensão mínima informada pela ECU (0142): ${Obd.fmt(m.volts)} V.")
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
                decreased -> out.add("O contador de perdas de sincronismo diminuiu (${vals.distinct().joinToString(" -> ") { Obd.fmt(it) }}): " +
                    "possível reinício da ECU ou estouro do contador. Não dá para concluir perda de sinal.")
                last > first -> out.add("O contador de perdas de sincronismo mudou de ${Obd.fmt(first)} para ${Obd.fmt(last)}. " +
                    "Pode indicar perda de sincronismo, mas o significado exato não foi confirmado para esta ECU; " +
                    "confirme com osciloscópio no sensor de rotação (CKP) e de fase (CMP).")
            }
        }
        return out
    }

    private fun outcomeText(o: String?) = when (o) {
        Outcome.STARTED -> "marcada como PEGOU"
        Outcome.NOT_STARTED -> "marcada como NÃO PEGOU"
        Outcome.INCONCLUSIVE -> "marcada como inconclusiva"
        else -> "resultado não marcado"
    }

    private fun attempt(a: AttemptWindow, r: CrankReport): List<String> {
        val id = a.id
        val out = mutableListOf<String>()
        val dur = ((a.endMs ?: r.durationMs) - a.startMs).coerceAtLeast(1)
        out.add("Tentativa $id (${outcomeText(a.outcome)}, ${Obd.fmt(dur / 1000.0)} s):")
        if (r.silences.any { id in it.attempts }) {
            out.add("  ATENÇÃO: a ECU parou de responder durante esta tentativa, com o adaptador ativo e a chave ligada. " +
                "Verificar alimentação da ECU, relé principal, fusíveis, massas e a rede de diagnóstico; o resultado da " +
                "confirmação com 0100 e do cabeçalho está em eventos.csv (ECU_PROBE). Não conclui defeito da ECU sozinho.")
        }
        val pts = r.rpm.filter { it.attempt == id }
        if (pts.isEmpty()) { out.add("  Nenhuma leitura de RPM durante a marcação."); return out }
        val ok = pts.filter { it.status == QueryStatus.OK && it.rpm != null }
        if (ok.isEmpty()) {
            out.add("  RPM indisponível (${counts(pts)}). Isso NÃO é RPM zero: a ECU não respondeu ou a resposta foi inválida. " +
                "Verificar primeiro a comunicação (adaptador, alimentação e massa da ECU) antes de suspeitar de sensores.")
            return out
        }
        val rate = ok.size * 1000.0 / dur
        val maxGap = ok.map { it.ms }.zipWithNext().maxOfOrNull { (x, y) -> y - x }
        val coverage = "${ok.size} de ${pts.size} leituras válidas, ${Obd.fmt(rate)} por segundo" +
            (maxGap?.let { ", maior intervalo $it ms" } ?: "")
        val max = ok.maxOf { it.rpm!! }
        when {
            max == 0.0 -> out.add("  RPM válida igual a 0 durante o giro marcado ($coverage). " +
                "É um indício de que a ECU não percebeu rotação, não uma prova de defeito: confirmar com osciloscópio " +
                "no sensor de rotação (CKP), chicote e conector durante a falha antes de trocar peças.")
            a.outcome == Outcome.STARTED -> out.add("  Rotação registrada (máximo ${Obd.fmt(max)} rpm; $coverage). " +
                "Serve de referência de partida boa para comparar com uma que falhe.")
            else -> out.add("  A ECU informou rotação (máximo ${Obd.fmt(max)} rpm; $coverage). " +
                "Isso mostra que algum giro foi percebido, mas não comprova sinal de rotação íntegro em toda a janela " +
                "nem sincronismo correto. Comparar com uma partida boa gravada nas mesmas condições.")
        }
        if (rate < MIN_RPM_RATE) out.add("  Resolução baixa: menos de ${Obd.fmt(MIN_RPM_RATE)} leituras de RPM por segundo; " +
            "uma partida curta pode ter passado entre leituras. Use \"Preparar\" com o carro funcionando para o app pular sinais sem resposta.")
        val bad = pts.size - ok.size
        if (bad > 0) out.add("  $bad leitura(s) de RPM sem resposta válida: ${counts(pts)}")
        return out
    }
}
