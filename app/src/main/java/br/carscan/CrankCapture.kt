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

    /**
     * Periodos do perfil completo, pelo que os sinais fizeram nas gravacoes do carro (dez/2026): sincronismo, bomba e
     * estado do motor mudam em instantes; contadores, adaptacoes e batentes nao mudaram em minutos. O que nao
     * estiver aqui usa [OTHER_FULL_MS].
     */
    val FULL_PERIODS: Map<String, Long> = buildMap {
        for (k in listOf("2016", "2014", "2161", "281C", "2010")) put(k, 500L)
        for (k in listOf("ATRV", "0142", "2162", "2005", "202D", "2804", "2048", "2862", "2882", "2885", "FDE5")) put(k, 1000L)
        for (k in listOf("2004", "240B", "2449", "202E", "2807", "2414", "2003")) put(k, 1500L)
        for (k in listOf("244A", "2031", "2030", "2033", "2246", "284D", "284E", "2850", "2059", "2025", "2C04", "200E",
            "2099", "2822", "2021", "2022", "2887", "0103", "0106", "0107")) put(k, 3000L)
        for (k in listOf("2036", "2047", "206D", "209A", "20DC", "210E", "2156", "215B", "215D", "218D", "222D", "2241",
            "2457", "245D", "2493", "2494", "24C4", "24C9", "281B", "2841", "2842", "2843", "2844", "2847", "2848", "2849",
            "284A", "2851", "2852", "2873", "2881", "28B1", "2C03", "F423", "0121", "0131")) put(k, 60_000L)
    }
    const val OTHER_FULL_MS = 10_000L
    /** Perfil completo: pedidos entre duas leituras de RPM (cada linha de dados.csv junta esses pedidos). */
    const val READS_PER_ROW = 4

    fun period(key: String, full: Boolean = false) =
        if (full) FULL_PERIODS[key] ?: OTHER_FULL_MS else PERIODS[key] ?: 2000L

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
        val out = mutableListOf(Channel("ATRV", period("ATRV", full)))
        for (pid in pids(caps, full)) out.add(Channel("01%02X".format(pid), period("01%02X".format(pid), full), pid = pid))
        for (did in caps.dids) out.add(Channel(did, period(did, full), did = did))
        return out.sortedBy { it.periodMs }
    }

    /** Durante o giro: so tensao, sincronismo e bomba, alem da RPM em todo ciclo; e, mais espacados, os dois candidatos. */
    private val FOCUS_PERIODS = linkedMapOf("2016" to 200L, "2014" to 200L, "281C" to 200L, "ATRV" to 300L, "2005" to 300L,
        "202D" to 1000L, "2804" to 1000L)

    fun focusChannels(caps: Capabilities): List<Channel> {
        val out = channels(caps).filter { it.key in FOCUS_PERIODS }.map { it.copy(periodMs = FOCUS_PERIODS.getValue(it.key)) }
        // sem a tensao da ECU pelo 2005, usa o PID padrao
        return if (out.any { it.key == "2005" } || 0x42 !in caps.pids) out else out + Channel("0142", 300L, pid = 0x42)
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
    /** Leituras de RPM dentro de tentativas marcadas (as de fora entram so nos totais, para nao crescer sem limite). */
    val rpm: List<RpmPoint>,
    /** Tensao do adaptador dentro de tentativas marcadas. */
    val volts: List<VoltPoint>,
    /** Tensao informada pela ECU (0142) dentro de tentativas marcadas. */
    val ecuVolts: List<VoltPoint>,
    /** Valores distintos vistos de cada sinal de sincronismo. */
    val syncStates: Map<String, List<SigPoint>>,
    /** Contador de perdas de sincronismo: primeiro valor e cada mudanca. */
    val lossCounter: List<SigPoint>,
    val attempts: List<AttemptWindow>,
    val silences: List<Silence>,
    val reconnects: Int,
    /** Quantas leituras cada canal secundario recebeu. */
    val channelReads: Map<String, Int>,
    val rpmTotal: Int = rpm.size,
    val rpmOk: Int = rpm.count { it.status == QueryStatus.OK && it.rpm != null },
    val rpmMaxGapMs: Long? = null,
    val voltsMin: VoltPoint? = volts.minByOrNull { it.volts },
    val ecuVoltsMin: VoltPoint? = ecuVolts.minByOrNull { it.volts },
    /** Por tentativa: canal -> (leituras OK, leituras). */
    val attemptCoverage: Map<String, Map<String, Pair<Int, Int>>> = emptyMap(),
    /** A gravacao parou so para abrir um novo segmento (gravacao longa); continua na proxima sessao. */
    val segmented: Boolean = false,
    /** Texto de cada giro reconhecido (ver [SpinReport]). */
    val spins: List<String> = emptyList(),
) {
    fun summary(): List<String> = CrankAnalysis.summarize(this)
}

/** Tempos do modo Partida (ajustaveis nos testes). */
data class CrankTiming(
    val pidTimeoutMs: Long = 1000,
    val didTimeoutMs: Long = 1000,
    /** Pedidos seguidos sem resposta nenhuma da ECU para confirmar com 0100 e declarar silencio. */
    val silentAfter: Int = 3,
    /** Intervalo entre consultas enquanto a ECU esta em silencio. */
    val silentPollMs: Long = 250,
    /** Depois de [silentSlowAfterMs] de silencio, consulta mais devagar (poupa adaptador e bateria). null = nunca. */
    val silentPollSlowMs: Long? = null,
    val silentSlowAfterMs: Long = 120_000,
    /** Com a ECU em silencio, reconfirma com 0100 a cada tanto (o 0100 pode voltar antes do 010C). */
    val silentProbeMs: Long = 2_000,
    /** Esperas antes de cada tentativa de reconexao do Bluetooth (politica limitada). */
    val reconnectDelaysMs: List<Long> = listOf(1000, 3000, 10000),
    val maxBackoffMs: Long = 30000,
    /** Fecha a sessao se a ECU ficar em silencio por mais que isso (gravacao automatica). null = nunca. */
    val closeAfterSilenceMs: Long? = null,
    /** Fecha e abre um novo segmento depois desse tempo, fora de tentativa (gravacao longa). null = nunca. */
    val maxSegmentMs: Long? = null,
    /** Fotos de falhas: espera o motor responder estavel por esse numero de ciclos antes de ler. */
    val dtcAfterOkCycles: Int = 3,
    val dtcTimeoutMs: Long = 1000,
)

/**
 * Modo Partida / vigia: le RPM em todo ciclo e os demais sinais intercalados por prioridade, gravando tudo
 * em disco. Tolera a ECU sumir (chave desligada) e o Bluetooth cair (reconexao limitada).
 * Com [full], usa o perfil completo so com o motor funcionando estavel e fora de tentativa; na partida, sem
 * resposta ou com rotacao instavel, volta ao perfil enxuto de partida.
 * Com [complete] (modo Renault, o padrao), o perfil completo vale o tempo todo, tambem com o motor parado; so
 * durante o giro (marcado, ou reconhecido por [SpinWatch]) le so o essencial ([CrankProfile.focusChannels]).
 * Em todos os modos, um giro que nao pega dispara na hora a leitura de falhas da injecao e da UCH.
 * Somente leitura: nao envia comando de atuador, escrita ou apagamento de falhas.
 */
class CrankCapture(
    elm: Elm327,
    private val session: Session,
    private val caps: Capabilities,
    private val timing: CrankTiming = CrankTiming(),
    private val reconnect: (() -> Elm327?)? = null,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val full: Boolean = false,
    /** Fotos das falhas (03/07/0A/0101/0202) no inicio, depois de cada tentativa e no fim, em falhas.csv. */
    private val dtcSnapshots: Boolean = false,
    /**
     * Gravacao automatica: confirma a identidade da central durante a captura (0100) quando ela nao estava
     * confirmada no inicio. Os DIDs da preparacao esperam essa confirmacao; se a central identificada tiver outro
     * perfil preparado (esta funcao devolve true), a sessao fecha fora de tentativa e a proxima usa esse perfil.
     */
    private val betterProfile: ((Elm327) -> Boolean)? = null,
    private val complete: Boolean = false,
    /** Ultima partida boa, para comparar com um giro que nao pega. */
    private val goodStart: GoodStart? = null,
    /** Chamado ao fim de cada giro reconhecido e de novo quando as falhas dele forem lidas, com o texto pronto. */
    private val onSpin: (Spin, List<String>) -> Unit = { _, _ -> },
) {
    private var elm: Elm327 = elm
    /** Adaptador em uso (troca numa reconexao): quem chamou continua com este depois do fim. */
    val currentElm: Elm327 get() = elm
    /** DIDs da preparacao suspensos: a reconexao achou outra ECU (identificacao diferente da preparacao). */
    private var didsSuspended = false
    /** Identidade da central ainda nao confirmada nesta gravacao (so com [betterProfile]). */
    private var identityPending = betterProfile != null && !(caps.ecu.isNotEmpty() && caps.ecu == elm.ecuSignature)
    /** DIDs da preparacao esperando a identidade: nao entram como evidencia antes da confirmacao. */
    private var didsPending = identityPending && caps.dids.isNotEmpty()
    private var lastIdentityCheckMs: Long? = null
    private var restartForProfile = false
    private var lastProtocolCheckMs: Long? = null
    private val leanCaps = caps.copy(dids = caps.dids.filter { it in Discovery.CRANK_DIDS })
    private val leanChannels = CrankProfile.channels(leanCaps, false)
    private val fullChannels = if (full || complete) CrankProfile.channels(caps, true) else leanChannels
    private val focusChannels = CrankProfile.focusChannels(leanCaps)
    private var useFull = complete
    private var focus = false
    private val spinWatch = SpinWatch()
    private val spinLines = mutableListOf<String>()
    private var failedSpin: Pair<Spin, List<String>>? = null
    /** Texto do ultimo giro, para a tela. */
    @Volatile var lastSpin: List<String> = emptyList()
        private set

    /** Ultima leitura de cada coluna, para a tela. */
    data class Latest(val cell: Cell, val ms: Long)
    private val latest = HashMap<String, Latest>()
    /** Bytes de cada DID, aprendidos na leitura individual: sem isso ele nao entra num pedido de varios. */
    private val didLength = HashMap<String, Int>()
    private var multiFails = 0

    private class TransportLost(msg: String) : Exception(msg)

    private class ChannelState(var lastMs: Long? = null, var fails: Int = 0, var reads: Int = 0)

    // resultados (limitados: fora das tentativas so os totais)
    private val rpm = mutableListOf<RpmPoint>()
    private var rpmTotal = 0
    private var rpmOk = 0
    private var lastOkRpmMs: Long? = null
    private var maxGap: Long? = null
    private val volts = mutableListOf<VoltPoint>()
    private var voltsMin: VoltPoint? = null
    private val ecuVolts = mutableListOf<VoltPoint>()
    private var ecuVoltsMin: VoltPoint? = null
    private val sync = LinkedHashMap<String, MutableList<SigPoint>>()
    private val loss = mutableListOf<SigPoint>()
    private val silences = mutableListOf<Silence>()
    private var reconnects = 0
    private val coverage = LinkedHashMap<String, LinkedHashMap<String, Pair<Int, Int>>>()

    // vigia da ECU
    private var noAnswerInRow = 0
    private var timeoutsInRow = 0
    private var silent = false
    private var rpmUnavailableLogged = false
    private val lostConfirmed = mutableSetOf<String>()
    private var lastProbeMs = 0L
    private var lastSilenceEndMs: Long? = null
    private var lastLoss: Double? = null
    /** Desde quando a RPM esta valida e acima de 500 sem interrupcao (motor funcionando). */
    private var stableSince: Long? = null
    private var okStreak = 0

    // fotos de falhas: uma consulta por ciclo, so com a ECU respondendo e fora de tentativa
    private class DtcJob(val label: String, val modes: ArrayDeque<String>, val reads: MutableList<Obd.DtcRead> = mutableListOf(),
                         /** Giro que nao pegou: le ja, com a chave ainda ligada, sem esperar motor estavel. */
                         val urgent: Boolean = false)
    private val dtcJobs = ArrayDeque<DtcJob>()
    private var lastAttemptSeen: String? = null

    private val state = (fullChannels + leanChannels).associate { it.key to ChannelState() }
    private val startMs = session.elapsedMs()

    /** Endereco de resposta esperado: so em CAN 11 bits o app sabe que a injecao e a 7E8. */
    private val rx: String? get() = if (elm.isCan11) RenaultDuster.RX else null

    private fun effectivePeriod(ch: Channel): Long {
        val s = state.getValue(ch.key)
        if (s.fails < 3) return ch.periodMs
        val factor = 1L shl minOf(s.fails - 2, 8)
        return minOf(ch.periodMs * factor, maxOf(timing.maxBackoffMs, ch.periodMs))
    }

    /**
     * O canal secundario mais atrasado em relacao ao seu periodo, ou null se nenhum venceu. Canal ainda nao lido
     * conta como lido um periodo antes do inicio: entra na disputa pela prioridade, sem furar a fila dos rapidos.
     */
    private fun pickDue(channels: List<Channel>, now: Long, accept: (Channel) -> Boolean = { true }): Channel? {
        var best: Channel? = null
        // perfil completo: sem nenhum vencido, adianta o mais proximo de vencer em vez de deixar o adaptador parado
        var bestScore = if (useFull || focus) 0.0 else 1.0
        for (ch in channels) {
            if (!accept(ch)) continue
            if ((didsSuspended || didsPending) && ch.did != null) continue
            val p = effectivePeriod(ch)
            val last = state.getValue(ch.key).lastMs ?: (startMs - p)
            val score = (now - last).toDouble() / p
            if (score > bestScore || (best == null && score >= bestScore)) { best = ch; bestScore = score }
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

    private fun cover(attempt: String?, key: String, ok: Boolean) {
        if (attempt == null) return
        val m = coverage.getOrPut(attempt) { LinkedHashMap() }
        val (a, b) = m[key] ?: (0 to 0)
        m[key] = (a + if (ok) 1 else 0) to (b + 1)
    }

    private fun put(cells: MutableMap<String, Cell>, id: String, unit: String, q: QueryResult, value: Any?,
                    attempt: String?, boundary: Boolean) {
        session.sample(id, unit, q.status, value, q, attempt, if (boundary) "FRONTEIRA_TENTATIVA" else "OK")
        cells[id] = Cell(value, q.status)
        if (q.status == QueryStatus.TRANSPORT_ERROR) throw TransportLost(q.error ?: "Bluetooth")
    }

    private fun addVolt(list: MutableList<VoltPoint>, p: VoltPoint, min: VoltPoint?): VoltPoint {
        if (p.attempt != null) list.add(p)
        return if (min == null || p.volts < min.volts) p else min
    }

    /** Sinais que cabem no mesmo pedido de [first]: DIDs de tamanho conhecido, pela mesma ordem de atraso. */
    private fun companions(first: Channel, channels: List<Channel>, now: Long, accept: (Channel) -> Boolean): List<Channel> {
        val group = mutableListOf(first)
        if (!elm.speed.multiDid || first.did !in didLength) return group
        while (group.size < FastRead.GROUP) {
            fun fits(c: Channel) = c !in group && c.did != null && c.did in didLength && state.getValue(c.key).fails == 0
            val next = pickDue(channels, now) { fits(it) && accept(it) } ?: pickDue(channels, now, ::fits) ?: break
            group.add(next)
        }
        return group
    }

    /**
     * Le o canal mais atrasado (e, se a central aceitar, mais dois no mesmo pedido). Null se nenhum venceu;
     * senao, true se a leitura cruzou a marcacao de tentativa.
     */
    private fun readNext(channels: List<Channel>, cells: MutableMap<String, Cell>, line: StringBuilder,
                         accept: (Channel) -> Boolean = { true }): Boolean? {
        val now = session.elapsedMs()
        val ch = pickDue(channels, now, accept) ?: return null
        val group = companions(ch, channels, now, accept)
        if (group.size > 1) {
            val (rs, a, b) = timed { Obd.queryRenaultMulti(elm, group.map { it.did!! }, didLength, timing.didTimeoutMs) }
            if (rs != null) {
                multiFails = 0
                for ((c, r) in group.zip(rs)) {
                    val st = state.getValue(c.key)
                    st.lastMs = now
                    st.reads++
                    if (takeDid(r, a, b, cells, line)) st.fails = 0 else st.fails++
                }
                return b
            }
            if (++multiFails >= 2) {
                elm.speed = elm.speed.copy(multiDid = false, multiHint = false)
                session.event("READ_SPEED", "pedido de vários sinais falhou $multiFails vezes seguidas: volta a um sinal por pedido")
            }
        }
        return readChannel(ch, cells, line)
    }

    /** Le um canal; devolve true se a leitura cruzou a marcacao de tentativa. */
    private fun readChannel(ch: Channel, cells: MutableMap<String, Cell>, line: StringBuilder): Boolean {
        val st = state.getValue(ch.key)
        st.lastMs = session.elapsedMs()
        st.reads++
        val success: Boolean
        val boundary: Boolean
        when {
            ch.isAdapterVoltage -> {
                val (res, a, b) = timed { elm.adapterVoltage() }
                val (q, v) = res
                boundary = b
                success = q.ok
                cover(a, ch.key, success)
                if (v != null && !b) voltsMin = addVolt(volts, VoltPoint(session.elapsedMs(), a, v), voltsMin)
                if (v != null) spinWatch.volts(v)
                line.append("  bat ${v?.let(Obd::fmt) ?: q.status.name}")
                put(cells, CrankProfile.ADAPTER_COLUMN.id, "V", q, v, a, b)
            }
            ch.pid != null -> {
                val col = CrankProfile.pidColumn(ch.pid)
                val (r, a, b) = timed { Obd.queryPid(elm, ch.pid, timeoutMs = timing.pidTimeoutMs, expectedRx = rx) }
                boundary = b
                success = r.status == QueryStatus.OK
                cover(a, ch.key, success)
                val value = (r.reading?.value as? Number)?.toDouble()
                if (ch.pid == 0x42 && value != null && !b) ecuVoltsMin = addVolt(ecuVolts, VoltPoint(session.elapsedMs(), a, value), ecuVoltsMin)
                if (ch.pid == 0x42 && value != null) spinWatch.ecuVolts(value)
                line.append("  ${col.id} ${r.reading?.value?.let(Obd::fmt) ?: r.status.name}")
                put(cells, col.id, col.unit, r.query, r.reading?.value, a, b)
            }
            else -> {
                val did = ch.did!!
                val (r, a, b) = timed { Obd.queryRenault(elm, did, timing.didTimeoutMs) }
                boundary = b
                success = takeDid(r, a, b, cells, line)
                if (success) didLength[did] = Obd.didLength(r)
            }
        }
        if (success) st.fails = 0 else st.fails++
        return boundary
    }

    /** Registra a leitura de um DID; devolve true se trouxe todos os sinais (OK sem valores e falha de campo). */
    private fun takeDid(r: DidResult, a: String?, b: Boolean, cells: MutableMap<String, Cell>, line: StringBuilder): Boolean {
        val did = r.did
        val sigs = RenaultDuster.BY_DID[did].orEmpty()
        val success = r.status == QueryStatus.OK && sigs.all { it in r.values }
        cover(a, did, success)
        for (sig in sigs) {
            val s = r.statusOf(sig)
            val x = r.values[sig]
            session.sample(CrankProfile.sigId(sig), sig.unit, s, x, r.query, a, if (b) "FRONTEIRA_TENTATIVA" else "OK")
            cells[CrankProfile.sigId(sig)] = Cell(x, s)
            line.append("\n   ${sig.name}: ${x?.let(Obd::fmt) ?: s.name} ${if (x != null) sig.unit else ""}")
            if (x != null) spinWatch.did(session.elapsedMs(), did, x)
            if (x == null || b) continue  // leitura na fronteira da marcacao fica fora das contas
            val p = SigPoint(session.elapsedMs(), a, x)
            if (did == "2016" || did == "2014") {
                val l = sync.getOrPut(sig.name) { mutableListOf() }
                if (l.none { it.value == x }) l.add(p)
            }
            if (did == "2162") {
                val prev = lastLoss
                if (prev != null && x != prev) session.event("SYNC_COUNTER_CHANGE",
                    "${Obd.fmt(prev)} -> ${Obd.fmt(x)}" + if (x < prev) " (diminuiu: possível reinício da ECU ou estouro)" else "")
                if (prev == null || x != prev) { if (loss.size < 1000) loss.add(p) }
                lastLoss = x
            }
        }
        if (r.status == QueryStatus.TRANSPORT_ERROR) throw TransportLost(r.query.error ?: "Bluetooth")
        return success
    }

    /** Confirma com 0100. Erro de transporte interrompe; o resto volta classificado. */
    private fun probe(): Pair<Obd.Probe, QueryResult> {
        lastProbeMs = session.elapsedMs()
        val r = Obd.probeEcu(elm, timing.pidTimeoutMs, rx)
        if (r.second.status == QueryStatus.TRANSPORT_ERROR) throw TransportLost(r.second.error ?: "Bluetooth")
        return r
    }

    /** O adaptador em si responde? (ATRV com prompt). */
    private fun adapterAlive(): Pair<Boolean, String> {
        val (q, v) = elm.adapterVoltage()
        if (q.status == QueryStatus.TRANSPORT_ERROR) throw TransportLost(q.error ?: "Bluetooth")
        return q.ok to (v?.let { "ATRV ${Obd.fmt(it)} V" } ?: "ATRV ${q.status}")
    }

    /**
     * Vigia da ECU a partir do 010C, com estados separados:
     *  - prova de ECU respondendo: RPM valida ou resposta negativa (NRC) da origem certa;
     *  - neutro: resposta invalida (PARSE/UNEXPECTED), sem prompt (TIMEOUT) ou erro do adaptador, que nao provam nada;
     *  - sem resposta: NO DATA e erro de barramento. Depois de [CrankTiming.silentAfter] seguidas, confirma com 0100
     *    (eco 41 00 + bitmap) e com o ATRV; so declara silencio se a ECU nao responder E o adaptador estiver vivo.
     */
    private fun watchEcu(status: QueryStatus, sentIn: String? = session.attemptId, crossed: Boolean = false) {
        val now = session.elapsedMs()
        when (status) {
            QueryStatus.OK, QueryStatus.NEGATIVE_RESPONSE -> {
                noAnswerInRow = 0; timeoutsInRow = 0
                if (silent) endSilence(now, "voltou a responder ao 010C")
                if (status != QueryStatus.OK && !rpmUnavailableLogged) {
                    rpmUnavailableLogged = true
                    session.event("RPM_UNAVAILABLE", "ECU respondeu ao 010C com recusa ($status): ECU ativa, RPM indisponível")
                }
                if (status == QueryStatus.OK) rpmUnavailableLogged = false
                return
            }
            QueryStatus.PARSE_ERROR, QueryStatus.UNEXPECTED_RESPONSE -> {
                // estado desconhecido: nao conta como ausencia (a contagem e de NO DATA seguidos)
                noAnswerInRow = 0
                timeoutsInRow = 0
                checkProtocol(now)
                if (!rpmUnavailableLogged) {
                    rpmUnavailableLogged = true
                    session.event("RPM_UNAVAILABLE", "resposta inválida ao 010C ($status): não prova que a ECU está ativa nem parada")
                }
                return
            }
            QueryStatus.TIMEOUT, QueryStatus.ADAPTER_ERROR -> {
                noAnswerInRow = 0
                if (++timeoutsInRow == timing.silentAfter) session.event("ADAPTER_UNRESPONSIVE",
                    "$timeoutsInRow pedidos sem resposta do próprio adaptador ($status): estado da ECU desconhecido")
                return
            }
            QueryStatus.NO_DATA, QueryStatus.BUS_ERROR -> { noAnswerInRow++; timeoutsInRow = 0 }
            else -> return
        }
        if (!silent && noAnswerInRow >= timing.silentAfter) {
            val (kind, p) = probe()
            when (kind) {
                Obd.Probe.ALIVE, Obd.Probe.NEGATIVE -> {
                    noAnswerInRow = 0
                    if (!rpmUnavailableLogged) {
                        rpmUnavailableLogged = true
                        session.event("RPM_UNAVAILABLE", "010C sem resposta, mas a ECU respondeu ao 0100 (${p.status}): ECU ativa, RPM indisponível")
                    }
                    return
                }
                Obd.Probe.INVALID, Obd.Probe.ADAPTER -> {
                    noAnswerInRow = 0
                    if (kind == Obd.Probe.INVALID) checkProtocol(now)
                    session.event("ECU_PROBE", "0100 ${p.status} [${p.raw}]: confirmação inconclusiva, silêncio não declarado")
                    return
                }
                Obd.Probe.NO_ANSWER -> {
                    val (alive, atrv) = adapterAlive()
                    if (!alive) {
                        noAnswerInRow = 0
                        session.event("ADAPTER_UNRESPONSIVE", "010C e 0100 sem resposta e $atrv: não dá para saber se a ECU parou")
                        return
                    }
                    silent = true
                    silences.add(Silence(now, null, emptySet()))
                    if (session.attemptId == null) session.event("ECU_SILENT",
                        "010C e 0100 sem resposta (${p.status}); adaptador ativo ($atrv). Pode ser chave desligada: o app não lê o estado da chave.")
                }
            }
        }
        val a = session.attemptId
        if (silent && a != null && a !in lostConfirmed) {
            // so atribui a perda a tentativa se o 010C sem resposta foi enviado E respondido dentro dela
            if (crossed || sentIn != a) {
                if (now - lastProbeMs >= timing.silentProbeMs) recheckSilence(now)
            } else lostDuringAttempt(a, status)
        } else if (silent && now - lastProbeMs >= timing.silentProbeMs) recheckSilence(now)
    }

    /**
     * Silencio ja declarado: reconfirma com 0100 periodicamente. A central pode voltar a responder ao 0100 antes
     * do 010C (ou o 010C nunca voltar): isso encerra o silencio como "ECU ativa, RPM indisponivel", nao motor
     * funcionando. O evento historico (perda confirmada numa tentativa) continua registrado.
     */
    private fun recheckSilence(now: Long) {
        val (kind, p) = probe()
        when (kind) {
            Obd.Probe.ALIVE, Obd.Probe.NEGATIVE -> {
                if (kind == Obd.Probe.ALIVE) elm.updateSignature(p)?.let { session.event("ECU_IDENTIFIED", "identificação da ECU $it") }
                endSilence(now, "respondeu ao 0100 (${p.status}) com o 010C ainda sem resposta")
                rpmUnavailableLogged = true
                session.event("RPM_UNAVAILABLE", "ECU respondeu ao 0100 depois do silêncio, 010C ainda sem resposta: ECU ativa, RPM indisponível (não é motor funcionando)")
            }
            Obd.Probe.INVALID -> checkProtocol(now)
            else -> {}
        }
    }

    /**
     * Com o protocolo desconhecido (adaptador iniciado com a ignicao desligada), uma resposta ilegivel pode ser a
     * central acordando num formato que o app ainda nao espera: rele o ATDPN (no maximo 1 vez por segundo).
     */
    private fun checkProtocol(now: Long) {
        if (elm.protocolDetected) return
        if (lastProtocolCheckMs?.let { now - it < 1000 } == true) return
        lastProtocolCheckMs = now
        val change = try { elm.refreshProtocol() } catch (e: java.io.IOException) { throw TransportLost(e.message ?: "Bluetooth") }
        if (change != null) {
            rpmUnavailableLogged = false
            session.event("PROTOCOL_DETECTED", "protocolo $change (ATDPN) depois de a central acordar; leituras anteriores no formato antigo")
            session.putMeta(mapOf("protocol" to elm.protocol))
            if (betterProfile != null) identityPending = true
        }
    }

    /**
     * Gravacao iniciada antes de a central se identificar (marcacao ou queda de tensao com a ECU muda): com a
     * RPM respondendo e fora de tentativa, confirma a identidade pelo 0100. Igual a da preparacao: libera os DIDs.
     * Outra: os DIDs continuam fora e, se houver perfil preparado para ela, fecha para a proxima sessao usa-lo.
     */
    private fun confirmIdentity(now: Long) {
        lastIdentityCheckMs = now
        val (kind, p) = probe()
        if (kind != Obd.Probe.ALIVE) return
        elm.updateSignature(p)
        val sig = elm.ecuSignature
        if (sig.isEmpty()) return
        identityPending = false
        if (caps.ecu.isNotEmpty() && sig == caps.ecu) {
            session.putMeta(mapOf("ecu" to sig, "identificacao_ecu" to "confirmada durante a gravação"))
            if (didsPending) session.event("ECU_CONFIRMED", "identificação $sig igual à da preparação: DIDs da preparação liberados")
            else session.event("ECU_CONFIRMED", "identificação $sig igual à da preparação")
            didsPending = false
            return
        }
        session.putMeta(mapOf("ecu" to sig))
        val better = runCatching { betterProfile?.invoke(elm) == true }.getOrDefault(false)
        session.event("ECU_IDENTIFIED", "identificação $sig" + (if (caps.ecu.isNotEmpty()) " diferente da preparação (${caps.ecu})" else "") +
            if (better) ": há perfil preparado para esta central, a gravação continua num novo segmento com ele" else
                if (didsPending) ": DIDs da preparação continuam fora desta gravação" else "")
        if (better) restartForProfile = true
    }

    private fun endSilence(now: Long, why: String) {
        silent = false
        noAnswerInRow = 0
        lastSilenceEndMs = now
        val s = silences.removeAt(silences.lastIndex)
        silences.add(s.copy(endMs = now))
        session.event("ECU_RESPONDING", "$why após ${now - s.startMs} ms")
    }

    /**
     * Sem resposta com uma tentativa marcada: reenvia o cabecalho, confirma com 0100 e com o ATRV. So associa a
     * perda a tentativa depois dessa prova; se a central responder, encerra o silencio sem alerta.
     */
    private fun lostDuringAttempt(a: String, status: QueryStatus) {
        val header = if (elm.isCan11 && caps.dids.isNotEmpty()) (if (Obd.selectRenault(elm)) "cabeçalho reenviado OK" else "adaptador não confirmou o cabeçalho") else "cabeçalho não alterado"
        val (kind, p) = probe()
        val (alive, atrv) = adapterAlive()
        session.event("ECU_PROBE", "0100 ${p.status} [${p.raw}]; $atrv; protocolo ${elm.protocol}; $header")
        when {
            kind == Obd.Probe.ALIVE || kind == Obd.Probe.NEGATIVE -> endSilence(session.elapsedMs(), "respondeu ao 0100 de confirmação")
            kind == Obd.Probe.NO_ANSWER && alive && session.attemptId != a ->
                // a marcacao mudou durante a confirmacao: nao da para dizer em qual janela a perda aconteceu
                session.event("ECU_LOSS_AT_BOUNDARY", "010C e 0100 sem resposta, mas a tentativa $a mudou durante a confirmação: perda não atribuída à tentativa")
            kind == Obd.Probe.NO_ANSWER && alive -> {
                lostConfirmed.add(a)
                val s = silences.removeAt(silences.lastIndex)
                silences.add(s.copy(attempts = s.attempts + a))
                session.event("ECU_LOST_DURING_ATTEMPT",
                    "confirmado: 010C ($status) e 0100 sem resposta com a tentativa marcada e o adaptador ativo ($atrv)")
            }
            else -> session.event("ADAPTER_UNRESPONSIVE", "confirmação inconclusiva (0100 ${p.status}, $atrv): perda da ECU não confirmada")
        }
    }

    /** Motor funcionando estavel: RPM valida e acima de 500 sem interrupcao ha pelo menos 5 s. */
    private fun stableRunning(now: Long): Boolean = stableSince?.let { now - it >= 5000 } ?: false

    /** Acompanha o giro; quando termina, registra o resultado e, se nao pegou, poe a leitura de falhas na frente. */
    private fun trackSpin() {
        spinWatch.update(session.elapsedMs(), session.attemptId, silent)?.let(::spinEnded)
    }

    private fun spinEnded(s: Spin) {
        val ref = goodStart?.let { g -> runCatching { g.get(elm.ecuSignature) }.getOrNull() }
        val lines = SpinReport.lines(s, ref)
        spinLines.addAll(lines)
        lastSpin = lines
        session.event("SPIN_RESULT", lines.joinToString(" ") { it.trim() })
        when (s.end) {
            SpinEnd.STARTED -> runCatching { goodStart?.save(elm.ecuSignature, Csv.iso(session.wallMs()), s) }
            SpinEnd.NOT_STARTED, SpinEnd.LOST -> {
                session.protect("giro ${s.id} ${s.end.text}")
                failedSpin = s to lines
                if (s.end == SpinEnd.NOT_STARTED && dtcSnapshots && dtcJobs.none { it.urgent })
                    dtcJobs.addFirst(DtcJob("falha_${s.id}", ArrayDeque(FAILED_SPIN_MODES.filter { elm.isCan11 || it !in Obd.FAULT_MODULES }), urgent = true))
            }
            SpinEnd.INTERRUPTED -> {}
        }
        onSpin(s, lines)
    }

    /** Junta os codigos lidos logo depois do giro ao texto dele. Sem resposta nao e "nenhuma falha". */
    private fun spinFaults(job: DtcJob) {
        val (s, lines) = failedSpin ?: return
        val ok = job.reads.filter { it.status == QueryStatus.OK }
        val parts = mutableListOf<String>()
        fun part(name: String, match: (Obd.DtcRead) -> Boolean) {
            val r = ok.filter(match)
            parts.add("$name: " + if (r.isEmpty()) "sem resposta" else r.flatMap { it.codes }.distinct().joinToString(", ").ifEmpty { "nenhuma" })
        }
        part("injeção") { it.mode in listOf("03", "07") || it.mode.startsWith("INJ") }
        part("imobilizador/UCH") { it.mode.startsWith("UCH") }
        val text = "  Falhas lidas logo depois do giro: ${parts.joinToString("; ")}."
        spinLines.add(spinLines.lastIndexOf(lines.last()) + 1, text)
        lastSpin = lines + text
        failedSpin = null
        onSpin(s, lastSpin)
    }

    private fun chooseProfile(now: Long): List<Channel> {
        // giro em andamento, ou marcado e o motor ainda nao firmou: so o essencial, o mais rapido possivel
        focus = spinWatch.active || (session.attemptId != null && !stableRunning(now))
        val channels = chooseBase(now)
        return if (focus) focusChannels else channels
    }

    private fun chooseBase(now: Long): List<Channel> {
        if (!full && !complete) return leanChannels
        val want = if (complete) session.attemptId == null && !silent && !spinWatch.active else session.attemptId == null && !silent && stableRunning(now) && (lastSilenceEndMs?.let { now - it > 10_000 } ?: true)
        if (want != useFull) {
            useFull = want
            session.event("PROFILE_SWITCH", if (want) "perfil completo (${if (complete) "fora do giro" else "motor funcionando estável"})" else "perfil de partida (sinais críticos)")
        }
        return if (useFull) fullChannels else leanChannels
    }

    private fun queueDtc(label: String) {
        if (dtcSnapshots) dtcJobs.addLast(DtcJob(label, ArrayDeque(Obd.DTC_MODES)))
    }

    /** Uma consulta de falhas, so com a ECU respondendo e fora de tentativa. Devolve true se usou o ciclo. */
    private fun dtcStep(): Boolean {
        val job = dtcJobs.firstOrNull() ?: return false
        if (job.urgent) {
            if (silent || spinWatch.active) return false
            dtcQuery(job)
            return true
        }
        // so com o motor funcionando estavel: com a chave ligada e o motor parado, uma consulta de falhas poderia
        // ocupar o adaptador bem no comeco do giro
        if (silent || session.attemptId != null || okStreak < timing.dtcAfterOkCycles || !stableRunning(session.elapsedMs())) return false
        dtcQuery(job)
        return true
    }

    private fun dtcQuery(job: DtcJob) {
        val mode = job.modes.removeFirst()
        val reads = try {
            if (mode !in Obd.FAULT_MODULES) Obd.dtcRead(elm, mode, timing.dtcTimeoutMs)
            else Obd.moduleDtcRead(elm, mode, minOf(timing.dtcTimeoutMs, 600)).also {
                // volta ja para a injecao: o usuario pode girar de novo
                if (caps.dids.isNotEmpty()) Obd.selectRenault(elm) else Obd.resetHeaders(elm)
            }
        } catch (e: java.io.IOException) { throw TransportLost(e.message ?: "Bluetooth") }
        session.dtcRows(job.label, reads)
        job.reads.addAll(reads)
        if (job.modes.isEmpty()) {
            dtcJobs.remove(job)
            session.event("DTC_SNAPSHOT", session.dtcSummary(job.label, job.reads))
            if (job.urgent) spinFaults(job)
        }
    }

    /** Mede a leitura rapida uma vez por conexao, so com o motor estavel e fora de tentativa (nunca num giro). */
    private fun measureSpeed() {
        if (elm.speed.measured || !elm.isCan11 || silent || session.attemptId != null || !stableRunning(session.elapsedMs())) return
        try { FastRead.measure(elm, timing.didTimeoutMs) } catch (e: java.io.IOException) { throw TransportLost(e.message ?: "Bluetooth") }
        session.event("READ_SPEED", elm.speed.note)
    }

    /** Tabela para a tela, na ordem das colunas: ultimo valor de cada sinal e a idade, se tiver mais de 5 s. */
    fun table(): String {
        val now = session.elapsedMs()
        return session.columns.joinToString("\n") { c ->
            val l = latest[c.id]
            val v = when { l == null -> "..."; l.cell.status != QueryStatus.OK -> l.cell.status.name; else -> "${Obd.fmt(l.cell.value ?: "")} ${c.unit}" }
            "%-34s %s".format(c.label, v) + (l?.takeIf { now - it.ms > 5000 }?.let { "  (há ${(now - it.ms) / 1000} s)" } ?: "")
        }
    }

    private fun cycle(isRunning: () -> Boolean, onCycle: (String) -> Unit) {
        val wall = session.wallMs()
        val ms = session.elapsedMs()
        val cells = LinkedHashMap<String, Cell>()
        val line = StringBuilder()
        var boundary = false
        var rowAttempt = session.attemptId
        try {
            val (r, a, b) = timed { Obd.queryPid(elm, 0x0C, timeoutMs = timing.pidTimeoutMs, expectedRx = rx) }
            rowAttempt = a
            boundary = b
            val v = (r.reading?.value as? Number)?.toDouble()
            put(cells, "rpm", "rpm", r.query, r.reading?.value, a, b)
            val now = session.elapsedMs()
            rpmTotal++
            if (r.status == QueryStatus.OK && v != null) {
                rpmOk++; okStreak++
                lastOkRpmMs?.let { maxGap = maxOf(maxGap ?: 0, now - it) }
                lastOkRpmMs = now
            } else okStreak = 0
            spinWatch.rpm(now, v)
            if (a != null || b) rpm.add(RpmPoint(now, a, r.status, v, b))
            cover(a, "010C", r.status == QueryStatus.OK && !b)
            stableSince = if (r.status == QueryStatus.OK && v != null && v >= 500.0) (stableSince ?: now) else null
            line.append("rpm ${v?.let(Obd::fmt) ?: r.status.name}")
            watchEcu(r.status, a, b)
            trackSpin()
            if (identityPending && !silent && r.status == QueryStatus.OK && session.attemptId == null &&
                (lastIdentityCheckMs?.let { now - it >= 2000 } ?: true)) confirmIdentity(now)
            // tentativa encerrada: foto das falhas depois que a ECU estiver respondendo
            val cur = session.attemptId
            if (lastAttemptSeen != null && cur != lastAttemptSeen) queueDtc("apos_$lastAttemptSeen")
            lastAttemptSeen = cur
            if (silent) {
                // so confirma que o adaptador continua vivo; o resto espera a ECU voltar
                leanChannels.firstOrNull { it.isAdapterVoltage }?.let { boundary = readChannel(it, cells, line) || boundary }
                line.append("  (ECU sem resposta)")
            } else if (isRunning() && !dtcStep()) {
                measureSpeed()
                val channels = chooseProfile(session.elapsedMs())
                val reads = if (useFull) CrankProfile.READS_PER_ROW else 1
                for (i in 0 until reads) {
                    // marcaram um giro (ou PARAR) no meio da linha: volta ja para a RPM e os sinais da partida
                    if (i > 0 && (!isRunning() || session.attemptId != cur || (useFull && spinWatch.active))) break
                    // metade dos pedidos vai para sinais ainda nao lidos, para a tabela encher logo no comeco
                    val fresh = if (useFull && i % 2 == 1) readNext(channels, cells, line) { state.getValue(it.key).reads == 0 } else null
                    boundary = (fresh ?: readNext(channels, cells, line) ?: break) || boundary
                    trackSpin()
                }
            }
        } finally {
            val at = session.elapsedMs()
            for ((id, c) in cells) latest[id] = Latest(c, at)
            session.row(cells, wall, ms, if (boundary) "FRONTEIRA_TENTATIVA" else "OK", rowAttempt)
            onCycle(Csv.iso(wall).substring(11, 23) + (session.attemptId?.let { " [$it]" } ?: "") + "  " + line)
        }
        if (silent) {
            val since = silences.lastOrNull()?.startMs ?: session.elapsedMs()
            val slow = timing.silentPollSlowMs
            pause(if (slow != null && session.elapsedMs() - since > timing.silentSlowAfterMs) slow else timing.silentPollMs, isRunning)
        }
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
            if (!e.speed.measured) e.speed = elm.speed  // mesmo adaptador: aproveita a medicao da conexao anterior
            elm = e
            didLength.clear()
            reconnects++
            noAnswerInRow = 0
            timeoutsInRow = 0
            if (e.isCan11 && caps.dids.isNotEmpty()) Obd.selectRenault(e)
            val p = runCatching { e.request("0100", timing.pidTimeoutMs, rx) }.getOrNull()
            val ecuChange = p?.takeIf { it.ok }?.let { e.updateSignature(it) }
            if (caps.ecu.isNotEmpty() && e.ecuSignature.isNotEmpty() && e.ecuSignature != caps.ecu && caps.dids.isNotEmpty() && !didsSuspended) {
                didsSuspended = true
                session.event("ECU_CHANGED", "identificação ${e.ecuSignature} diferente da preparação (${caps.ecu}): " +
                    "DIDs da preparação suspensos nesta gravação; RPM e tensão continuam")
            } else if (ecuChange != null) session.event("ECU_IDENTIFIED", "identificação da ECU $ecuChange")
            session.event("RECONNECTED", "adaptador pronto; protocolo ${e.protocol}; ECU ${
                if (p?.ok == true) "respondeu ao 0100" else "sem resposta ao 0100 (${p?.status})"}" +
                if (e.initIssues.isNotEmpty()) "; inicialização: ${e.initIssues.joinToString(", ")}" else "")
            if (caps.protocol.isNotEmpty() && e.protocol != caps.protocol)
                session.event("PROTOCOL_CHANGED", "protocolo ${caps.protocol} -> ${e.protocol}: sinais da preparação podem não valer")
            return true
        }
        return false
    }

    /**
     * Grava ate [isRunning] ficar falso, a ECU sumir por mais que [CrankTiming.closeAfterSilenceMs], o segmento
     * passar de [CrankTiming.maxSegmentMs] ou a reconexao falhar. Sempre fecha a sessao (finally), inclusive em
     * erro, preservando o que ja foi gravado. A primeira leitura e sempre a RPM: fotos de falhas so depois.
     */
    fun run(isRunning: () -> Boolean, onCycle: (String) -> Unit = {}): CrankReport {
        var cycles = 0
        var endReason = "parado pelo usuário"
        var complete = true
        var transportOk = true
        var segmented = false
        try {
            if (elm.speed.measured) session.event("READ_SPEED", elm.speed.note)
            queueDtc("inicio")
            while (isRunning()) {
                val limit = timing.closeAfterSilenceMs
                val since = silences.lastOrNull()?.takeIf { silent }?.startMs
                if (limit != null && since != null && session.elapsedMs() - since > limit) {
                    endReason = "ECU sem resposta por mais de ${limit / 60000} min (provavelmente carro desligado)"
                    break
                }
                if (restartForProfile && session.attemptId == null && !silent) {
                    endReason = "central identificada: a gravação continua num novo segmento com o perfil preparado dela"
                    segmented = true
                    break
                }
                val seg = timing.maxSegmentMs
                if (seg != null && session.elapsedMs() > seg && session.attemptId == null && !silent) {
                    endReason = "segmento de ${seg / 60000} min concluído (a gravação continua na próxima sessão)"
                    segmented = true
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
            spinWatch.interrupt(session.elapsedMs())?.let(::spinEnded)
            if (dtcSnapshots && transportOk && !silent) {
                // o que ficou na fila (ex.: tentativa no fim) e a foto final, de uma vez
                runCatching {
                    while (dtcJobs.isNotEmpty()) {
                        val j = dtcJobs.first()
                        if (j.label == "inicio" && j.reads.isEmpty()) {
                            dtcJobs.removeFirst()
                            session.event("DTC_SNAPSHOT", "inicio: não lida (ECU sem resposta estável); vale a foto do fim")
                            continue
                        }
                        if (j.urgent) { while (j.modes.isNotEmpty()) dtcQuery(j); continue }
                        while (j.modes.isNotEmpty()) j.reads.addAll(Obd.dtcRead(elm, j.modes.removeFirst(), timing.dtcTimeoutMs).also { session.dtcRows(j.label, it) })
                        dtcJobs.removeFirst()
                        session.event("DTC_SNAPSHOT", session.dtcSummary(j.label, j.reads))
                    }
                    session.dtc("fim", Obd.DTC_MODES.flatMap { Obd.dtcRead(elm, it, timing.dtcTimeoutMs) })
                }.onFailure { session.event("DTC_SNAPSHOT", "fim: falhou (${it.message})") }
            }
            for (j in dtcJobs) session.event("DTC_SNAPSHOT", "${j.label}: não lida (ECU sem resposta ou gravação encerrada)")
        } catch (e: Exception) {
            endReason = "erro: ${e.message ?: e.javaClass.simpleName}"
            complete = false
            session.event("ERROR", e.toString())
        } finally {
            if (lostConfirmed.isNotEmpty()) session.protect("perda da ECU confirmada em ${lostConfirmed.joinToString(", ")}")
            session.close(endReason, complete)
        }
        val report = report(cycles, endReason, complete, segmented)
        session.summaryProvider = { report.copy(attempts = session.attemptWindows()).summary() }
        runCatching { session.writeSummary(report.summary()) }
        return report
    }

    private companion object {
        /** Depois de um giro que nao pegou, nesta ordem: o que pode sumir ao desligar a chave primeiro. So leitura. */
        val FAILED_SPIN_MODES = listOf("07", "03", "UCH", "INJ", "0101", "0202")
    }

    private fun report(cycles: Int, endReason: String, complete: Boolean, segmented: Boolean) = CrankReport(
        cycles, session.elapsedMs(), endReason, complete, rpm, volts, ecuVolts, sync, loss,
        session.attemptWindows(), silences, reconnects, state.mapValues { it.value.reads },
        rpmTotal = rpmTotal, rpmOk = rpmOk, rpmMaxGapMs = maxGap, voltsMin = voltsMin, ecuVoltsMin = ecuVoltsMin,
        attemptCoverage = coverage, segmented = segmented, spins = spinLines.toList(),
    )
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
        val secs = r.durationMs / 1000.0
        val rate = if (secs > 0) r.rpmOk / secs else 0.0
        val gap = r.rpmMaxGapMs
        out.add("Resumo: ${r.cycles} ciclos em ${Obd.fmt(secs)} s, ${r.rpmOk} de ${r.rpmTotal} leituras de RPM válidas " +
            "(${Obd.fmt(rate)} por segundo${gap?.let { ", maior intervalo $it ms" } ?: ""}). Fim: ${r.endReason}.")
        if (!r.complete) out.add("Gravação incompleta: os dados até a interrupção foram salvos.")
        if (r.reconnects > 0) out.add("O Bluetooth caiu e reconectou ${r.reconnects} vez(es); veja eventos.csv.")
        if (r.segmented) out.add("Gravação longa: continua na próxima sessão (mesma cadeia em sessao.properties).")

        if (r.attempts.isEmpty()) {
            out.add("Nenhuma tentativa de partida foi marcada (botão \"Marcar giro\"). " +
                if (r.spins.isEmpty()) "Sem essa marcação o app não tira conclusão sobre rotação; os dados ficam só como registro."
                else "Os giros abaixo foram reconhecidos sozinhos, pelo sincronismo.")
        }
        for (a in r.attempts) out.addAll(attempt(a, r))

        if (r.spins.isNotEmpty()) out.add("Giros reconhecidos pela central:")
        out.addAll(r.spins)

        val outside = r.silences.filter { it.attempts.isEmpty() }
        if (outside.isNotEmpty()) {
            val total = outside.sumOf { (it.endMs ?: r.durationMs) - it.startMs } / 1000.0
            out.add("A ECU não respondeu (010C e 0100) ${outside.size} vez(es) fora das tentativas (${Obd.fmt(total)} s no total), " +
                "com o adaptador ativo. O app não lê o estado da chave: com a chave desligada isso é esperado; " +
                "se a chave estava ligada, vale investigar alimentação e comunicação da ECU.")
        }
        r.voltsMin?.let { m ->
            out.add("Tensão mínima do adaptador (ATRV, no conector OBD) em toda a gravação: ${Obd.fmt(m.volts)} V. " +
                "É amostrada; o mínimo real pode ter sido menor.")
        }
        r.ecuVoltsMin?.let { m ->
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
            out.add("  ATENÇÃO: a ECU parou de responder (010C e 0100, confirmado) durante esta tentativa, com o adaptador ativo (o app não lê o estado da chave). " +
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
        if (pts.isEmpty()) { out.add("  Nenhuma leitura de RPM durante a marcação: evidência insuficiente."); coverageLine(r, id)?.let { out.add(it) }; return out }
        val ok = pts.filter { it.status == QueryStatus.OK && it.rpm != null }
        if (ok.isEmpty()) {
            out.add("  RPM indisponível (${counts(pts)}). Isso NÃO é RPM zero: a ECU não respondeu ou a resposta foi inválida. " +
                "Verificar primeiro a comunicação (adaptador, alimentação e massa da ECU) antes de suspeitar de sensores.")
            coverageLine(r, id)?.let { out.add(it) }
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
        coverageLine(r, id)?.let { out.add(it) }
        return out
    }

    /** Cobertura por sinal na tentativa (leituras validas / leituras). */
    private fun coverageLine(r: CrankReport, id: String): String? {
        val m = r.attemptCoverage[id] ?: return null
        if (m.isEmpty()) return null
        return "  Leituras por sinal nesta tentativa (válidas/total): " + m.entries.joinToString(", ") { "${it.key} ${it.value.first}/${it.value.second}" }
    }
}
