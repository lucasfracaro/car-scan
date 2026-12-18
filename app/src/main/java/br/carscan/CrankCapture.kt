package br.carscan

/**
 * Uma leitura de RPM. [attempt] = tentativa marcada no envio do pedido; [boundary] = a marcacao mudou
 * entre o envio e a resposta (a amostra fica fora das contas da tentativa).
 */
data class RpmPoint(val ms: Long, val attempt: String?, val status: QueryStatus, val rpm: Double?, val boundary: Boolean = false)

/** Uma leitura de tensao (ATRV do adaptador ou 0142 da ECU). */
data class VoltPoint(val ms: Long, val attempt: String?, val volts: Double)

/** Valor de um sinal Renault ao longo do tempo (sincronismo, contador de perdas). */
data class SigPoint(val ms: Long, val attempt: String?, val value: Double)

/**
 * Periodo em que nem o 010C nem a confirmacao com 0100 tiveram resposta da ECU, com o adaptador ativo.
 * [attempts] = tentativas marcadas durante o silencio.
 */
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

    /** Periodo dos sinais fora da lista de partida (perfil completo). */
    const val OTHER_PID_MS = 2000L
    const val OTHER_DID_MS = 3000L

    fun period(key: String, default: Long = 2000L) = PERIODS[key] ?: default

    /** PIDs padrao que o perfil le (alem do 010C). [full] = todos os que a central anuncia e o app decodifica. */
    fun pids(caps: Capabilities, full: Boolean): List<Int> {
        val base = listOf(0x42, 0x05, 0x0F).filter { pid ->
            // sem bitmap (central nao informou), tenta as temperaturas; a 0142 so se anunciada
            pid in caps.pids || (caps.pids.isEmpty() && pid != 0x42)
        }
        if (!full) return base
        return base + caps.pids.filter { it != 0x0C && it !in base && (it in Obd.PIDS || it == 0x03) }.sorted()
    }

    /**
     * Canais secundarios (tudo menos o 010C), na ordem de prioridade.
     * [full] = perfil completo (gravacao automatica): todos os PIDs e DIDs que responderam.
     */
    fun channels(caps: Capabilities, full: Boolean = false): List<Channel> {
        val out = mutableListOf(Channel("ATRV", period("ATRV")))
        for (pid in pids(caps, full)) out.add(Channel("01%02X".format(pid), period("01%02X".format(pid), OTHER_PID_MS), pid = pid))
        for (did in caps.dids) out.add(Channel(did, period(did, OTHER_DID_MS), did = did))
        return out.sortedBy { it.periodMs }
    }

    fun pidColumn(pid: Int): Column = PID_COLUMNS[pid]
        ?: Column("pid_01%02X".format(pid), Obd.PIDS[pid]?.name ?: if (pid == 0x03) "Sistema combustivel" else "01%02X".format(pid),
            Obd.PIDS[pid]?.unit ?: "")

    fun sigId(sig: RSig) = "did_${sig.did}_${sig.bix}_${sig.len}"

    fun columns(caps: Capabilities, full: Boolean = false): List<Column> {
        val cols = mutableListOf(ADAPTER_COLUMN, PID_COLUMNS.getValue(0x0C))
        for (pid in pids(caps, full)) cols.add(pidColumn(pid))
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
    /** Pedidos seguidos sem resposta nenhuma da ECU para confirmar com 0100 e declarar silencio. */
    val silentAfter: Int = 3,
    /** Intervalo entre consultas enquanto a ECU esta em silencio (poupa o adaptador e a bateria). */
    val silentPollMs: Long = 500,
    /** Esperas antes de cada tentativa de reconexao do Bluetooth (politica limitada). */
    val reconnectDelaysMs: List<Long> = listOf(1000, 3000, 10000),
    val maxBackoffMs: Long = 30000,
    /** Fecha a sessao se a ECU ficar em silencio por mais que isso (gravacao automatica). null = nunca. */
    val closeAfterSilenceMs: Long? = null,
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
    full: Boolean = false,
    /** Foto das falhas (03/07/0A/0101) no inicio e no fim, gravada em falhas.csv. */
    private val dtcSnapshots: Boolean = false,
) {
    private var elm: Elm327 = elm
    private val channels = CrankProfile.channels(caps, full)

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
    private var noAnswerInRow = 0
    private var silent = false
    private var rpmUnavailableLogged = false
    private val flaggedAttempts = mutableSetOf<String>()
    private var lastLoss: Double? = null

    private val state = channels.associate { it.key to ChannelState() }

    /** Endereco de resposta esperado: so em CAN 11 bits o app sabe que a injecao e a 7E8. */
    private val rx: String? get() = if (elm.isCan11) RenaultDuster.RX else null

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

    /** Executa [read] anotando a tentativa do envio e se a marcacao mudou ate a resposta. */
    private inline fun <T> timed(read: () -> T): Triple<T, String?, Boolean> {
        val before = session.attemptId
        val r = read()
        val after = session.attemptId
        return Triple(r, if (before == after) before else before ?: after, before != after)
    }

    private fun put(cells: MutableMap<String, Cell>, id: String, unit: String, q: QueryResult, value: Any?,
                    attempt: String?, boundary: Boolean) {
        session.sample(id, unit, q.status, value, q, attempt, if (boundary) "FRONTEIRA_TENTATIVA" else "OK")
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
                val (res, a, b) = timed { elm.adapterVoltage() }
                val (q, v) = res
                status = q.status
                if (v != null && !b) volts.add(VoltPoint(session.elapsedMs(), a, v))
                line.append("  bat ${v?.let(Obd::fmt) ?: q.status.name}")
                put(cells, CrankProfile.ADAPTER_COLUMN.id, "V", q, v, a, b)
            }
            ch.pid != null -> {
                val col = CrankProfile.pidColumn(ch.pid)
                val (r, a, b) = timed { Obd.queryPid(elm, ch.pid, timeoutMs = timing.pidTimeoutMs, expectedRx = rx) }
                status = r.status
                val value = (r.reading?.value as? Number)?.toDouble()
                if (ch.pid == 0x42 && value != null && !b) ecuVolts.add(VoltPoint(session.elapsedMs(), a, value))
                line.append("  ${col.id} ${r.reading?.value?.let(Obd::fmt) ?: r.status.name}")
                put(cells, col.id, col.unit, r.query, r.reading?.value, a, b)
            }
            else -> {
                val did = ch.did!!
                val (r, a, b) = timed { Obd.queryRenault(elm, did, timing.didTimeoutMs) }
                status = r.status
                for (sig in RenaultDuster.BY_DID[did].orEmpty()) {
                    val s = r.statusOf(sig)
                    val x = r.values[sig]
                    session.sample(CrankProfile.sigId(sig), sig.unit, s, x, r.query, a, if (b) "FRONTEIRA_TENTATIVA" else "OK")
                    cells[CrankProfile.sigId(sig)] = Cell(x, s)
                    line.append("\n   ${sig.name}: ${x?.let(Obd::fmt) ?: s.name} ${if (x != null) sig.unit else ""}")
                    if (x == null) continue
                    val p = SigPoint(session.elapsedMs(), a, x)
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

    /** Confirma se a ECU responde com o 0100 (PID que toda central OBD atende). */
    private fun probe(): QueryResult {
        val q = elm.request("0100", timing.pidTimeoutMs, rx)
        if (q.status == QueryStatus.TRANSPORT_ERROR) throw TransportLost(q.error ?: "Bluetooth")
        return q
    }

    /**
     * Vigia da ECU a partir do 010C. Qualquer resposta da central (positiva, negativa, truncada) prova que ela
     * esta viva; so NO DATA, timeout e erro de barramento contam como "sem resposta". Antes de declarar silencio,
     * confirma com 0100. Erro do proprio adaptador nao conta para nenhum lado.
     */
    private fun watchEcu(status: QueryStatus) {
        val now = session.elapsedMs()
        when (status) {
            QueryStatus.OK, QueryStatus.NEGATIVE_RESPONSE, QueryStatus.UNEXPECTED_RESPONSE, QueryStatus.PARSE_ERROR -> {
                noAnswerInRow = 0
                if (silent) endSilence(now, "voltou a responder ao 010C")
                if (status != QueryStatus.OK && !rpmUnavailableLogged) {
                    rpmUnavailableLogged = true
                    session.event("RPM_UNAVAILABLE", "ECU respondeu ao 010C, mas sem RPM válida ($status)")
                }
                if (status == QueryStatus.OK) rpmUnavailableLogged = false
                return
            }
            QueryStatus.NO_DATA, QueryStatus.TIMEOUT, QueryStatus.BUS_ERROR -> noAnswerInRow++
            else -> return
        }
        if (!silent && noAnswerInRow >= timing.silentAfter) {
            val p = probe()
            if (p.ok) {
                noAnswerInRow = 0
                if (!rpmUnavailableLogged) {
                    rpmUnavailableLogged = true
                    session.event("RPM_UNAVAILABLE", "010C sem resposta, mas a ECU respondeu ao 0100: ECU viva, RPM indisponível")
                }
                return
            }
            silent = true
            silences.add(Silence(now, null, emptySet()))
            if (session.attemptId == null) session.event("ECU_SILENT",
                "010C e 0100 sem resposta (${p.status}); adaptador ativo. Pode ser chave desligada: o app não lê o estado da chave.")
        }
        val a = session.attemptId
        if (silent && a != null) {
            val s = silences.removeAt(silences.lastIndex)
            silences.add(s.copy(attempts = s.attempts + a))
            if (flaggedAttempts.add(a)) lostDuringAttempt(status)
        }
    }

    private fun endSilence(now: Long, why: String) {
        silent = false
        val s = silences.removeAt(silences.lastIndex)
        silences.add(s.copy(endMs = now))
        session.event("ECU_RESPONDING", "$why após ${now - s.startMs} ms")
    }

    /** ECU muda durante uma tentativa marcada: registra e confirma com PID conhecido e cabecalho. */
    private fun lostDuringAttempt(status: QueryStatus) {
        session.event("ECU_LOST_DURING_ATTEMPT", "010C sem resposta ($status) com a tentativa marcada (chave ligada)")
        val header = if (elm.isCan11 && caps.dids.isNotEmpty()) (if (Obd.selectRenault(elm)) "cabeçalho reenviado OK" else "adaptador não confirmou o cabeçalho") else "cabeçalho não alterado"
        val p = probe()
        session.event("ECU_PROBE", "0100 ${p.status} [${p.raw}]; protocolo ${elm.protocol}; $header")
        if (p.ok) endSilence(session.elapsedMs(), "respondeu ao 0100 de confirmação")
    }

    private fun cycle(isRunning: () -> Boolean, onCycle: (String) -> Unit) {
        val wall = session.wallMs()
        val ms = session.elapsedMs()
        val cells = LinkedHashMap<String, Cell>()
        val line = StringBuilder()
        try {
            val (r, a, b) = timed { Obd.queryPid(elm, 0x0C, timeoutMs = timing.pidTimeoutMs, expectedRx = rx) }
            val v = (r.reading?.value as? Number)?.toDouble()
            put(cells, "rpm", "rpm", r.query, r.reading?.value, a, b)
            rpm.add(RpmPoint(session.elapsedMs(), a, r.status, v, b))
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
        if (silent) pause(timing.silentPollMs, isRunning)
    }

    /** Espera em fatias curtas, parando assim que [isRunning] ficar falso (PARAR durante a espera). */
    private fun pause(ms: Long, isRunning: () -> Boolean) {
        var left = ms
        while (left > 0 && isRunning()) {
            val step = minOf(left, 200)
            sleep(step)
            left -= step
        }
    }

    /** Tenta reconectar com esperas crescentes e cancelaveis. Devolve true se voltou. */
    private fun tryReconnect(isRunning: () -> Boolean): Boolean {
        val rc = reconnect ?: return false
        for ((i, delay) in timing.reconnectDelaysMs.withIndex()) {
            pause(delay, isRunning)
            if (!isRunning()) return false
            session.event("RECONNECT_ATTEMPT", "${i + 1} de ${timing.reconnectDelaysMs.size}")
            val e = runCatching { rc() }.getOrNull() ?: continue
            if (!isRunning()) return false
            elm = e
            reconnects++
            noAnswerInRow = 0
            if (e.isCan11 && caps.dids.isNotEmpty()) Obd.selectRenault(e)
            val p = runCatching { e.request("0100", timing.pidTimeoutMs, rx) }.getOrNull()
            session.event("RECONNECTED", "adaptador pronto; protocolo ${e.protocol}; ECU ${
                if (p?.ok == true) "respondeu ao 0100" else "sem resposta ao 0100 (${p?.status})"}" +
                if (e.initIssues.isNotEmpty()) "; inicialização: ${e.initIssues.joinToString(", ")}" else "")
            return true
        }
        return false
    }

    private fun snapshot(label: String) {
        if (!dtcSnapshots) return
        runCatching { session.dtc(label, Obd.dtcSnapshot(elm, timing.pidTimeoutMs)) }
            .onFailure { session.event("DTC_SNAPSHOT", "$label: falhou (${it.message})") }
    }

    /**
     * Grava ate [isRunning] ficar falso, a ECU sumir por mais que [CrankTiming.closeAfterSilenceMs] ou a
     * reconexao falhar. Sempre fecha a sessao (finally), inclusive em erro, preservando o que ja foi gravado.
     */
    fun run(isRunning: () -> Boolean, onCycle: (String) -> Unit = {}): CrankReport {
        var cycles = 0
        var endReason = "parado pelo usuário"
        var complete = true
        var transportOk = true
        try {
            snapshot("inicio")
            while (isRunning()) {
                val limit = timing.closeAfterSilenceMs
                val since = silences.lastOrNull()?.takeIf { silent }?.startMs
                if (limit != null && since != null && session.elapsedMs() - since > limit) {
                    endReason = "ECU sem resposta por mais de ${limit / 60000} min (provavelmente carro desligado)"
                    break
                }
                try {
                    cycle(isRunning, onCycle)
                    cycles++
                } catch (e: TransportLost) {
                    cycles++
                    session.event("DISCONNECT", e.message ?: "")
                    if (!tryReconnect(isRunning)) {
                        transportOk = false
                        if (isRunning()) {
                            endReason = "conexão Bluetooth perdida: ${e.message}"
                            complete = false
                        }
                        break
                    }
                }
            }
            if (transportOk && !silent) snapshot("fim")
        } catch (e: Exception) {
            endReason = "erro: ${e.message ?: e.javaClass.simpleName}"
            complete = false
            session.event("ERROR", e.toString())
        } finally {
            session.close(endReason, complete)
        }
        val report = CrankReport(cycles, session.elapsedMs(), endReason, complete, rpm, volts, ecuVolts, sync, loss,
            session.attemptWindows(), silences, reconnects, state.mapValues { it.value.reads })
        runCatching { session.writeSummary(report.summary()) }
        return report
    }
}

/**
 * Interpretacao prudente do modo Partida. So fala de rotacao dentro de uma tentativa marcada pelo usuario,
 * separa "sem resposta" de "RPM valida zero", exige cobertura minima e nunca afirma defeito de peca.
 */
object CrankAnalysis {
    const val LOW_VOLTAGE = 9.6
    /** Abaixo disso, uma partida curta pode passar entre duas leituras de RPM. */
    const val MIN_RPM_RATE = 2.0
    /** Lacuna maxima (inclusive no inicio e no fim da janela) para a tentativa ter cobertura suficiente. */
    const val MAX_GAP_MS = 1000L
    const val MIN_VALID = 3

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
            out.add("A ECU não respondeu (010C e 0100) ${outside.size} vez(es) fora das tentativas (${Obd.fmt(total)} s no total), " +
                "com o adaptador ativo. O app não lê o estado da chave: com a chave desligada isso é esperado; " +
                "se a chave estava ligada, vale investigar alimentação e comunicação da ECU.")
        }
        r.volts.minByOrNull { it.volts }?.let { m ->
            out.add("Tensão mínima do adaptador (ATRV, no conector OBD) em toda a gravação: ${Obd.fmt(m.volts)} V. " +
                "É amostrada; o mínimo real pode ter sido menor.")
        }
        r.ecuVolts.minByOrNull { it.volts }?.let { m ->
            out.add("Tensão mínima informada pela ECU (0142) em toda a gravação: ${Obd.fmt(m.volts)} V (outro ponto físico que o ATRV).")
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
        val end = a.endMs ?: r.durationMs
        val dur = (end - a.startMs).coerceAtLeast(1)
        out.add("Tentativa $id (${outcomeText(a.outcome)}, ${Obd.fmt(dur / 1000.0)} s):")
        if (r.silences.any { id in it.attempts }) {
            out.add("  ATENÇÃO: a ECU parou de responder (010C e 0100) durante esta tentativa, com o adaptador ativo e a chave ligada. " +
                "Verificar alimentação da ECU, relé principal, fusíveis, massas e a rede de diagnóstico; o resultado da " +
                "confirmação com 0100 e do cabeçalho está em eventos.csv (ECU_PROBE). Não conclui defeito da ECU sozinho.")
        }
        r.volts.filter { it.attempt == id }.minByOrNull { it.volts }?.let { m ->
            out.add("  Tensão mínima do adaptador (ATRV) nesta tentativa: ${Obd.fmt(m.volts)} V" +
                if (m.volts < LOW_VOLTAGE) " — abaixo de ${Obd.fmt(LOW_VOLTAGE)} V (referência genérica, não especificação da ECU): " +
                    "vale medir a queda de tensão na bateria, cabos e massas durante a partida." else ".")
        }
        r.ecuVolts.filter { it.attempt == id }.minByOrNull { it.volts }?.let { m ->
            out.add("  Tensão mínima informada pela ECU (0142) nesta tentativa: ${Obd.fmt(m.volts)} V.")
        }
        val boundary = r.rpm.count { it.boundary && it.attempt == id }
        val pts = r.rpm.filter { it.attempt == id && !it.boundary }
        if (boundary > 0) out.add("  $boundary leitura(s) de RPM cruzaram o início/fim da marcação e ficaram fora das contas.")
        if (pts.isEmpty()) { out.add("  Nenhuma leitura de RPM durante a marcação: evidência insuficiente."); return out }
        val ok = pts.filter { it.status == QueryStatus.OK && it.rpm != null }
        if (ok.isEmpty()) {
            out.add("  RPM indisponível (${counts(pts)}). Isso NÃO é RPM zero: a ECU não respondeu ou a resposta foi inválida. " +
                "Verificar primeiro a comunicação (adaptador, alimentação e massa da ECU) antes de suspeitar de sensores.")
            return out
        }
        val times = ok.map { it.ms }
        val edgeStart = times.first() - a.startMs
        val edgeEnd = end - times.last()
        val maxGap = (listOf(edgeStart, edgeEnd) + times.zipWithNext().map { (x, y) -> y - x }).max()
        val rate = ok.size * 1000.0 / dur
        val coverage = "${ok.size} de ${pts.size} leituras válidas, ${Obd.fmt(rate)} por segundo, maior lacuna $maxGap ms " +
            "(início ${edgeStart} ms, fim ${edgeEnd} ms)"
        val max = ok.maxOf { it.rpm!! }
        val enough = ok.size >= MIN_VALID && maxGap <= MAX_GAP_MS && ok.size * 2 >= pts.size
        when {
            !enough && max == 0.0 -> out.add("  Evidência insuficiente: RPM válida 0 em parte da janela, mas com cobertura baixa ($coverage). " +
                "Não dá para concluir que a ECU não percebeu rotação.")
            max == 0.0 -> out.add("  RPM válida igual a 0 durante o giro marcado ($coverage). " +
                "É um indício de que a ECU não percebeu rotação, não uma prova de defeito: confirmar com osciloscópio " +
                "no sensor de rotação (CKP), chicote e conector durante a falha antes de trocar peças.")
            a.outcome == Outcome.STARTED -> out.add("  Rotação registrada (máximo ${Obd.fmt(max)} rpm; $coverage). " +
                "Serve de referência de partida boa para comparar com uma que falhe.")
            else -> out.add("  A ECU informou rotação (máximo ${Obd.fmt(max)} rpm; $coverage). " +
                "Isso mostra que algum giro foi percebido, mas não comprova sinal de rotação íntegro em toda a janela " +
                "nem sincronismo correto. Comparar com uma partida boa gravada nas mesmas condições.")
        }
        if (rate < MIN_RPM_RATE || maxGap > MAX_GAP_MS) out.add("  Resolução baixa: menos de ${Obd.fmt(MIN_RPM_RATE)} leituras de RPM por segundo " +
            "ou lacuna acima de $MAX_GAP_MS ms; uma partida curta pode ter passado entre leituras. " +
            "Use \"Preparar partida\" com o carro funcionando para o app pular sinais sem resposta.")
        val bad = pts.size - ok.size
        if (bad > 0) out.add("  $bad leitura(s) de RPM sem resposta válida: ${counts(pts)}")
        return out
    }
}
