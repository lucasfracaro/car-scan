package br.carscan

/** Preferencias da gravacao automatica. */
data class AutoSettings(
    val retentionDays: Int = 7,
    val maxBytes: Long = 500L * 1024 * 1024,
    /** Intervalo entre tentativas de achar o adaptador quando ele nao esta ao alcance. */
    val idleRetryMs: Long = 60_000,
    /** Intervalo entre consultas 0100 com o adaptador conectado e a central ainda sem responder. */
    val ecuPollMs: Long = 5_000,
    /** A gravacao continua por esse tempo com a ECU em silencio (parada curta), depois fecha o arquivo. */
    val closeAfterSilenceMs: Long = 30 * 60_000,
)

/**
 * Gravacao automatica (sem tocar no celular): procura o adaptador, espera a central responder, grava com o
 * perfil completo (ou o de partida, ou o minimo) ate a central sumir por muito tempo ou o adaptador ficar fora
 * de alcance, e volta a procurar. Aplica o limite de dias/espaco depois de cada gravacao.
 * Somente leitura no carro.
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
    private val timing: (AutoSettings) -> CrankTiming = { CrankTiming(silentPollMs = 1000, closeAfterSilenceMs = it.closeAfterSilenceMs) },
    private val onReport: (Session, CrankReport) -> Unit = { _, _ -> },
    /** true enquanto ha adaptador conectado (o servico segura o processador acordado so nesse periodo). */
    private val awake: (Boolean) -> Unit = {},
) {
    /** Sessao gravando agora (para marcar partida pela notificacao). */
    @Volatile var current: Session? = null
        private set

    private fun pause(ms: Long) {
        var left = ms
        while (left > 0 && isEnabled()) { val s = minOf(left, 500); sleep(s); left -= s }
    }

    fun prune(): Retention.Result {
        val s = settings()
        return Retention.prune(store.root, s.retentionDays, s.maxBytes, keep = setOfNotNull(current?.dir))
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
                status("Adaptador fora de alcance; nova tentativa em ${cfg.idleRetryMs / 1000} s")
                pause(cfg.idleRetryMs)
                continue
            }
            awake(true)
            status("Adaptador conectado; esperando a central responder (ligue a chave)")
            if (waitEcu(elm, cfg)) {
                status("Gravando")
                runCatching { record(elm, cfg) }.onFailure { status("Erro na gravação: ${it.message}") }
            }
        }
        awake(false)
        status("Desligado")
    }

    /** Espera a central responder ao 0100. Devolve false se o adaptador caiu ou o modo foi desligado. */
    private fun waitEcu(elm: Elm327, cfg: AutoSettings): Boolean {
        while (isEnabled()) {
            val q = elm.request("0100", 2000)
            if (q.status == QueryStatus.TRANSPORT_ERROR) return false
            if (q.ok) return true
            pause(cfg.ecuPollMs)
        }
        return false
    }

    /** Uma gravacao: do momento em que a central responde ate ela sumir por muito tempo ou o Bluetooth cair. */
    fun record(elm: Elm327, cfg: AutoSettings = settings()): CrankReport {
        val full = cache.get(elm.protocol, DiscoveryCache.SLOT_FULL)
        val caps = full ?: cache.get(elm.protocol, DiscoveryCache.SLOT_CRANK) ?: Capabilities.minimal(elm.protocol)
        val profile = when { full != null -> "completo"; caps.savedAt.isNotEmpty() -> "partida"; else -> "mínimo (faça a varredura completa)" }
        if (elm.isCan11 && caps.dids.isNotEmpty()) Obd.selectRenault(elm)
        val s = store.start("auto", CrankProfile.columns(caps, full != null), meta() + mapOf("perfil" to profile, "capacidades" to caps.savedAt))
        s.event("PROFILE", "Gravação automática, perfil $profile; DIDs ${caps.dids.joinToString(" ")}")
        current = s
        val report = try {
            CrankCapture(elm, s, caps, timing(cfg), reconnect = connect, sleep = sleep, full = full != null, dtcSnapshots = true)
                .run(isEnabled)
        } finally {
            current = null
        }
        onReport(s, report)
        runCatching { prune() }
        return report
    }
}
