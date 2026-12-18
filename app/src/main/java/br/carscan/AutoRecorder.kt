package br.carscan

import java.io.File

/** Preferencias da gravacao automatica. */
data class AutoSettings(
    val retentionDays: Int = 7,
    val maxBytes: Long = 500L * 1024 * 1024,
    /** Intervalo entre tentativas de achar o adaptador quando ele nao esta ao alcance. */
    val idleRetryMs: Long = 60_000,
    /** Logo depois de perder o adaptador (carro desligado ha pouco), tenta mais vezes. */
    val fastRetryMs: Long = 10_000,
    val fastRetryWindowMs: Long = 5 * 60_000,
    /** Vigia sem gravacao (adaptador conectado, central sem responder): intervalo entre 0100 + ATRV. */
    val ecuPollMs: Long = 2_000,
    /** A gravacao continua por esse tempo com a ECU em silencio (parada curta), depois fecha o arquivo. */
    val closeAfterSilenceMs: Long = 30 * 60_000,
    /** Gravacao longa e dividida em segmentos (mesma cadeia), fora de tentativa. */
    val maxSegmentMs: Long = 2 * 3600_000L,
    /** Quanto da vigia (antes da gravacao) entra no inicio da sessao. */
    val preRollMs: Long = 60_000,
    /** Queda do ATRV em relacao ao repouso que indica motor de partida girando (sem depender da ECU). */
    val crankDropV: Double = 1.0,
    /** Marcacao feita sem adaptador conectado vale para a gravacao que comecar ate esse tempo depois. */
    val markValidMs: Long = 5 * 60_000,
)

/**
 * Gravacao automatica (sem tocar no celular): procura o adaptador e, conectado, fica de vigia mesmo com a central
 * sem responder. A sessao comeca quando a central responde, quando o usuario marca uma partida (mesmo sem ECU) ou
 * quando o ATRV mostra queda de tensao tipica do motor de partida; os ultimos segundos da vigia entram no inicio
 * (pre-roll). Grava ate a central sumir por muito tempo ou o adaptador ficar fora de alcance, e volta a vigiar.
 * Sessoes seguidas formam uma cadeia (cadeia/segmento/sessao_anterior em sessao.properties), com o intervalo sem
 * gravacao explicitado. Somente leitura no carro.
 */
class AutoRecorder(
    /** Abre o Bluetooth e inicializa o ELM327; null se o adaptador nao estiver ao alcance. */
    private val connect: () -> Elm327?,
    private val store: SessionStore,
    private val cache: DiscoveryCache,
    private val settings: () -> AutoSettings,
    private val isEnabled: () -> Boolean,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val status: (String) -> Unit = {},
    private val meta: () -> Map<String, String> = { emptyMap() },
    private val timing: (AutoSettings) -> CrankTiming = {
        CrankTiming(silentPollMs = 250, silentPollSlowMs = 1000, closeAfterSilenceMs = it.closeAfterSilenceMs, maxSegmentMs = it.maxSegmentMs)
    },
    private val onReport: (Session, CrankReport) -> Unit = { _, _ -> },
    /** true enquanto ha adaptador conectado (o servico segura o processador acordado so nesse periodo). */
    private val awake: (Boolean) -> Unit = {},
    private val nanoTime: () -> Long = System::nanoTime,
    private val onCycle: (String) -> Unit = {},
) {
    /** Sessao gravando agora (para marcar partida pela notificacao). */
    @Volatile var current: Session? = null
        private set
    /** Ultima sessao gravada (para registrar o resultado de uma tentativa depois do fim). */
    @Volatile var last: Session? = null
        private set

    /** Marcacao feita sem gravacao em andamento (nanoTime), consumida pela proxima sessao. */
    @Volatile private var armedAt: Long? = null
    private var chain: String? = null
    private var segment = 0
    private var lastEndNanos: Long? = null
    private var lastSessionId: String? = null
    private var lostAdapterAt: Long? = null

    /** Uma amostra da vigia (antes de existir sessao). */
    private data class Watch(val nanos: Long, val wallMs: Long, val ecu: QueryResult, val atrv: QueryResult, val volts: Double?)
    private val ring = ArrayDeque<Watch>()

    sealed class Mark {
        data class Started(val id: String) : Mark()
        data class Ended(val id: String) : Mark()
        /** Sem gravacao: a marcacao abre a sessao na hora (ou na proxima conexao) ja com a tentativa aberta. */
        object Armed : Mark()
    }

    /** Botao "Marcar partida": liga/desliga a tentativa; sem gravacao, arma uma e registra em marcas.csv. */
    @Synchronized
    fun mark(): Mark {
        current?.let { s ->
            val id = s.toggleAttempt()
            return if (id != null) Mark.Started(id) else Mark.Ended(s.lastAttempt?.id ?: "?")
        }
        armedAt = nanoTime()
        runCatching {
            store.root.mkdirs()
            val f = File(store.root, "marcas.csv")
            if (!f.exists()) f.writeText(Csv.line(listOf("hora", "evento", "detalhes")) + "\n")
            f.appendText(Csv.line(listOf(Csv.iso(System.currentTimeMillis()), "MARK_WITHOUT_RECORDING",
                "partida marcada sem gravação em andamento; abre a próxima sessão")) + "\n")
        }
        return Mark.Armed
    }

    /** Resultado de uma tentativa (pela notificacao), mesmo depois do fim da gravacao. */
    fun setOutcome(attempt: String, outcome: String) {
        (current?.takeIf { s -> s.attemptWindows().any { it.id == attempt } } ?: last)?.setOutcome(attempt, outcome)
    }

    private fun pause(ms: Long) {
        var left = ms
        while (left > 0 && isEnabled()) { val s = minOf(left, 500); sleep(s); left -= s }
    }

    fun prune(): Retention.Result {
        val s = settings()
        val r = Retention.prune(store.root, s.retentionDays, s.maxBytes, keep = setOfNotNull(current?.dir))
        if (r.overLimit) status("Limite de espaço passado por gravações protegidas (tentativas sem pegar, incompletas): exporte e apague manualmente")
        return r
    }

    /** Laco principal; volta quando [isEnabled] ficar falso. */
    fun runLoop() {
        while (isEnabled()) {
            runCatching { prune() }
            val cfg = settings()
            status("Procurando o adaptador...")
            val elm = runCatching { connect() }.getOrNull()
            if (elm == null) {
                awake(false)
                val lost = lostAdapterAt
                val fast = lost != null && (nanoTime() - lost) / 1_000_000 < cfg.fastRetryWindowMs
                val wait = if (fast) cfg.fastRetryMs else cfg.idleRetryMs
                status("Adaptador fora de alcance; nova tentativa em ${wait / 1000} s")
                pause(wait)
                continue
            }
            awake(true)
            var e: Elm327 = elm
            while (isEnabled()) {
                val reason = watch(e, cfg) ?: break
                status("Gravando ($reason)")
                val report = runCatching { record(e, cfg, reason) }.onFailure { status("Erro na gravação: ${it.message}") }.getOrNull()
                // incompleta = adaptador caiu: procura de novo; completa = volta a vigiar com o mesmo adaptador
                if (report == null || !report.complete) break
            }
            lostAdapterAt = nanoTime()
        }
        awake(false)
        status("Desligado")
    }

    /**
     * Vigia com o adaptador conectado e sem gravacao: 0100 + ATRV a cada [AutoSettings.ecuPollMs], guardando os
     * ultimos [AutoSettings.preRollMs] em memoria. Devolve o motivo para comecar a gravar, ou null se o adaptador
     * caiu ou o modo foi desligado.
     */
    private fun watch(elm: Elm327, cfg: AutoSettings): String? {
        status("Adaptador conectado; vigiando (central sem responder ainda)")
        while (isEnabled()) {
            armedAt?.let { a ->
                if ((nanoTime() - a) / 1_000_000 <= cfg.markValidMs) return "partida marcada pelo usuário"
                armedAt = null
            }
            val q = elm.request("0100", 1000)
            if (q.status == QueryStatus.TRANSPORT_ERROR) return null
            val (vq, v) = elm.adapterVoltage()
            if (vq.status == QueryStatus.TRANSPORT_ERROR) return null
            val rest = ring.mapNotNull { it.volts }.sorted().let { if (it.isEmpty()) null else it[it.size / 2] }
            ring.addLast(Watch(nanoTime(), System.currentTimeMillis(), q, vq, v))
            while (ring.isNotEmpty() && (nanoTime() - ring.first().nanos) / 1_000_000 > cfg.preRollMs) ring.removeFirst()
            if (q.ok && q.responses.values.any { d -> d.size >= 6 && d[0] == 0x41 && d[1] == 0x00 }) return "central respondeu"
            if (v != null && rest != null && v <= rest - cfg.crankDropV) return "queda de tensão no ATRV (${Obd.fmt(rest)} -> ${Obd.fmt(v)} V): possível partida"
            if (v != null && rest != null && rest < 13.0 && v >= 13.3) return "tensão de carga no ATRV (${Obd.fmt(v)} V): motor provavelmente funcionando"
            pause(cfg.ecuPollMs)
        }
        return null
    }

    /** Uma gravacao: do motivo de inicio ate a central sumir por muito tempo, o segmento acabar ou o Bluetooth cair. */
    fun record(elm: Elm327, cfg: AutoSettings = settings(), reason: String = "central respondeu"): CrankReport {
        val full = cache.get(elm.protocol, DiscoveryCache.SLOT_FULL, elm.ecuSignature)
        val caps = full ?: cache.get(elm.protocol, DiscoveryCache.SLOT_CRANK, elm.ecuSignature) ?: Capabilities.minimal(elm.protocol)
        val profile = when { full != null -> "completo"; caps.savedAt.isNotEmpty() -> "partida"; else -> "mínimo (faça a varredura completa)" }
        if (elm.isCan11 && caps.dids.isNotEmpty()) Obd.selectRenault(elm)
        val now = nanoTime()
        val gapMs = lastEndNanos?.let { (now - it) / 1_000_000 }
        if (chain == null || gapMs == null || gapMs > 3 * 3600_000L) { chain = null; segment = 0 }
        segment++
        val m = LinkedHashMap(meta())
        m["perfil"] = profile
        m["capacidades"] = caps.savedAt
        m["protocol"] = elm.protocol
        m["ecu"] = elm.ecuSignature
        m["adapter"] = elm.idText ?: ""
        caps.vin?.let { m["vin"] = it }
        m["inicio_motivo"] = reason
        val s = store.start("auto", CrankProfile.columns(caps, full != null), m)
        if (chain == null) chain = s.id
        s.putMeta(mapOf("cadeia" to chain!!, "segmento" to segment.toString()) +
            (lastSessionId?.let { mapOf("sessao_anterior" to it) } ?: emptyMap()) +
            (gapMs?.let { mapOf("intervalo_desde_anterior_s" to (it / 1000).toString()) } ?: emptyMap()))
        s.event("PROFILE", "Gravação automática ($reason), perfil $profile; DIDs ${caps.dids.joinToString(" ")}")
        if (gapMs != null) s.event("GAP", "${gapMs / 1000} s sem gravação desde ${lastSessionId}: o que aconteceu nesse intervalo " +
            "(sem Bluetooth, adaptador dormindo ou carro desligado) não foi registrado")
        writePreRoll(s)
        armedAt?.let { a ->
            armedAt = null
            s.toggleAttempt()
            s.event("ATTEMPT_MARKED_EARLY", "marcada pela notificação ${(now - a) / 1_000_000 / 1000} s antes do início da gravação")
        }
        current = s
        val report = try {
            CrankCapture(elm, s, caps, timing(cfg), reconnect = connect, sleep = sleep, full = full != null, dtcSnapshots = true)
                .run(isEnabled, onCycle)
        } finally {
            current = null
            last = s
            lastEndNanos = nanoTime()
            lastSessionId = s.id
        }
        onReport(s, report)
        runCatching { prune() }
        return report
    }

    /** Escreve a vigia recente (antes da sessao existir) em amostras.csv, com ms negativos e qualidade PRE_ROLL. */
    private fun writePreRoll(s: Session) {
        if (ring.isEmpty()) return
        val now = nanoTime()
        val base = s.elapsedMs()
        for (w in ring) {
            val ms = base - (now - w.nanos) / 1_000_000
            s.sample("ecu_0100", "", w.ecu.status, null, w.ecu, attempt = null, quality = "PRE_ROLL", wallMs = w.wallMs, ms = ms)
            s.sample(CrankProfile.ADAPTER_COLUMN.id, "V", w.atrv.status, w.volts, w.atrv, attempt = null, quality = "PRE_ROLL", wallMs = w.wallMs, ms = ms)
        }
        s.event("PRE_ROLL", "${ring.size} leituras da vigia (0100 + ATRV) dos últimos ${(now - ring.first().nanos) / 1_000_000 / 1000} s antes da gravação")
        ring.clear()
    }
}
