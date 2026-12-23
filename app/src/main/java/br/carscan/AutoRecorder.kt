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
    private val goodStart: GoodStart? = null,
) {
    /** Sessao gravando agora (para marcar partida pela notificacao). */
    @Volatile var current: Session? = null
        private set
    /** Ultima sessao gravada (para registrar o resultado de uma tentativa depois do fim). */
    @Volatile var last: Session? = null
        private set

    /** Sessoes recentes (a atual e as ultimas fechadas), para o resultado chegar a gravacao certa. */
    private val recent = LinkedHashMap<String, Session>()

    /** Marcacao feita sem gravacao em andamento; a aberta inicia a proxima sessao ja com a tentativa aberta. */
    private class PreMark(val key: String, val nanos: Long, val wallMs: Long, var endNanos: Long? = null, var endWallMs: Long? = null,
                          var session: Session? = null, var attempt: String? = null, var outcome: String? = null)
    private val preMarks = mutableListOf<PreMark>()
    private var chain: String? = null
    private var segment = 0
    private var lastEndNanos: Long? = null
    private var lastSessionId: String? = null
    private var lostAdapterAt: Long? = null
    /** Adaptador usado na ultima gravacao (a captura pode ter reconectado e trocado o objeto). */
    @Volatile private var lastElm: Elm327? = null

    /** Uma amostra da vigia (antes de existir sessao). */
    private data class Watch(val nanos: Long, val wallMs: Long, val ecu: QueryResult, val atrv: QueryResult, val volts: Double?)
    private val ring = ArrayDeque<Watch>()

    /**
     * Resultado de um toque em "Marcar partida". [key] identifica a tentativa em todas as gravacoes
     * ("<sessao>/T1", ou "marca-<hora>" para uma marcacao feita antes de a gravacao abrir) e e o que
     * [setOutcome] recebe; [id] e o nome curto mostrado ao usuario.
     */
    sealed class Mark {
        data class Started(val id: String, val key: String) : Mark()
        data class Ended(val id: String, val key: String) : Mark()
        /** Sem gravacao: a marcacao abre a sessao na hora (ou na proxima conexao) ja com a tentativa aberta. */
        object Armed : Mark()
    }

    /** Botao "Marcar partida": liga/desliga a tentativa; sem gravacao, arma uma e registra em marcas.csv. */
    @Synchronized
    fun mark(): Mark {
        current?.let { s ->
            val id = s.toggleAttempt()
            return if (id != null) Mark.Started(id, "${s.id}/$id") else (s.lastAttempt?.id ?: "?").let { Mark.Ended(it, "${s.id}/$it") }
        }
        val wall = System.currentTimeMillis()
        // segundo toque antes de a gravacao abrir: fecha a janela marcada (nao arma de novo)
        preMarks.lastOrNull { it.endNanos == null && it.session == null }?.let { m ->
            m.endNanos = nanoTime(); m.endWallMs = wall
            journal("MARK_END", m.key, "fim da partida marcada sem gravação (${(m.endNanos!! - m.nanos) / 1_000_000 / 1000.0} s)")
            return Mark.Ended("marcada às ${Csv.iso(m.wallMs).substringAfter('T').take(8)}", m.key)
        }
        val m = PreMark("marca-${Csv.iso(wall)}", nanoTime(), wall)
        preMarks.add(m)
        journal("MARK_START", m.key, "partida marcada sem gravação em andamento; abre a próxima sessão")
        return Mark.Armed
    }

    /** Diario global das marcacoes feitas fora de gravacao (marcas.csv na pasta das sessoes). */
    private fun journal(event: String, key: String, details: String): Boolean =
        runCatching {
            store.root.mkdirs()
            val f = File(store.root, "marcas.csv")
            if (!f.exists()) f.writeText(Csv.line(listOf("hora", "evento", "marca", "detalhes")) + "\n")
            f.appendText(Csv.line(listOf(Csv.iso(System.currentTimeMillis()), event, key, details)) + "\n")
        }.isSuccess

    /** Prefixo em sessao.properties da marcacao feita antes da gravacao (marca_antes_1, _2...). */
    private fun metaKey(s: Session, m: PreMark) = "marca_antes_" + (preMarks.filter { it.session === s && it.attempt == null }.indexOf(m) + 1)

    /** Resultado de uma tentativa (pela notificacao), mesmo depois do fim da gravacao. */
    /**
     * Resultado de uma tentativa pela chave de [Mark] (mesmo depois do fim da gravacao, e nunca em outra sessao
     * com o mesmo "T1"). Devolve true se o resultado foi gravado.
     */
    @Synchronized
    fun setOutcome(key: String, outcome: String): Boolean {
        preMarks.firstOrNull { it.key == key }?.let { m ->
            val journaled = journal("MARK_RESULT", key, outcome)
            val s = m.session
            if (s == null) {
                // a gravacao ainda nao abriu: o resultado vai junto com a marcacao para a sessao quando ela abrir
                m.outcome = outcome
                return journaled
            }
            m.attempt?.let { return s.setOutcome(it, outcome) }
            m.outcome = outcome
            return s.note("MARK_RESULT", "resultado da partida marcada antes da gravação (${m.key}): $outcome",
                mapOf("${metaKey(s, m)}_resultado" to outcome))
        }
        val sid = key.substringBeforeLast('/', "")
        val attempt = key.substringAfterLast('/')
        val s = recent[sid] ?: return false
        return s.setOutcome(attempt, outcome)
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
            // mesma escolha de adaptador: aproveita a medicao de leitura rapida da ultima conexao
            lastElm?.let { if (!elm.speed.measured) elm.speed = it.speed }
            var e: Elm327 = elm
            while (isEnabled()) {
                val reason = watch(e, cfg) ?: break
                status("Gravando ($reason)")
                val report = runCatching { record(e, cfg, reason) }.onFailure { status("Erro na gravação: ${it.message}") }.getOrNull()
                // incompleta = adaptador caiu: procura de novo; completa = volta a vigiar com o adaptador em uso
                // (o da reconexao, se a captura reconectou)
                if (report == null || !report.complete) break
                lastElm?.let { e = it }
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
            if (pendingMarks(cfg)) return "partida marcada pelo usuário"
            var q = elm.request("0100", 1000)
            if (q.status == QueryStatus.TRANSPORT_ERROR) return null
            // init com a ignicao desligada: o protocolo fica desconhecido ("A0") e a resposta da central, quando ela
            // acorda, chega num formato que o app nao interpreta. Rele o ATDPN e repete o 0100.
            if (!elm.protocolDetected && q.status != QueryStatus.NO_DATA && q.status != QueryStatus.TIMEOUT) {
                elm.refreshProtocol()?.let { ch ->
                    identity.add("protocolo $ch (ATDPN) quando a central acordou")
                    q = elm.request("0100", 1000)
                    if (q.status == QueryStatus.TRANSPORT_ERROR) return null
                }
            }
            if (q.ok) elm.updateSignature(q)?.let { identity.add("identificação da ECU $it") }
            val (vq, v) = elm.adapterVoltage()
            if (vq.status == QueryStatus.TRANSPORT_ERROR) return null
            val rest = ring.mapNotNull { it.volts }.sorted().let { if (it.isEmpty()) null else it[it.size / 2] }
            ring.addLast(Watch(nanoTime(), System.currentTimeMillis(), q, vq, v))
            while (ring.isNotEmpty() && (nanoTime() - ring.first().nanos) / 1_000_000 > cfg.preRollMs) ring.removeFirst()
            if (q.ok && q.responses.values.any { d -> d.size >= 6 && d[0] == 0x41 && d[1] == 0x00 }) return "central respondeu"
            if (v != null && rest != null && v <= rest - cfg.crankDropV) return "queda de tensão no ATRV (${Obd.fmt(rest)} -> ${Obd.fmt(v)} V): possível partida"
            if (v != null && rest != null && rest < 13.0 && v >= 13.3) return "tensão de carga no ATRV (${Obd.fmt(v)} V): motor provavelmente funcionando"
            // espera em fatias curtas: uma marcacao feita agora abre a gravacao sem esperar o proximo ciclo
            var left = cfg.ecuPollMs
            while (left > 0 && isEnabled() && !pendingMarks(cfg)) { val st = minOf(left, 100); sleep(st); left -= st }
        }
        return null
    }

    /** Ha marcacao recente esperando gravacao? As vencidas (mais velhas que markValidMs) saem do diario. */
    @Synchronized
    private fun pendingMarks(cfg: AutoSettings): Boolean {
        val now = nanoTime()
        preMarks.removeAll { m ->
            (m.session == null && (now - m.nanos) / 1_000_000 > cfg.markValidMs).also {
                if (it) journal("MARK_EXPIRED", m.key, "nenhuma gravação começou em ${cfg.markValidMs / 60_000} min (adaptador fora de alcance?)")
            }
        }
        while (preMarks.size > 20 && preMarks.first().session != null) preMarks.removeAt(0)
        return preMarks.any { it.session == null }
    }

    /** Mudancas de protocolo/identificacao vistas na vigia, registradas na proxima sessao. */
    private val identity = mutableListOf<String>()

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
        // perfil da preparacao com a central ainda nao identificada nesta conexao: vale so como provisorio
        val confirmed = caps.ecu.isNotEmpty() && caps.ecu == elm.ecuSignature
        m["identificacao_ecu"] = when {
            caps.savedAt.isEmpty() -> "sem preparação"
            confirmed -> "confirmada"
            elm.ecuSignature.isEmpty() -> "provisória: a central ainda não respondeu ao 0100 nesta conexão"
            else -> "provisória: preparação sem identificação da central (refaça a varredura)"
        }
        if (!elm.protocolDetected) m["protocolo_status"] = "não detectado (adaptador iniciado com a central desligada)"
        val s = store.start("auto", CrankProfile.columns(caps, full != null), m)
        if (chain == null) chain = s.id
        s.putMeta(mapOf("cadeia" to chain!!, "segmento" to segment.toString()) +
            (lastSessionId?.let { mapOf("sessao_anterior" to it) } ?: emptyMap()) +
            (gapMs?.let { mapOf("intervalo_desde_anterior_s" to (it / 1000).toString()) } ?: emptyMap()))
        s.event("PROFILE", "Gravação automática ($reason), perfil $profile; DIDs ${caps.dids.joinToString(" ")}")
        if (gapMs != null) s.event("GAP", "${gapMs / 1000} s sem gravação desde ${lastSessionId}: o que aconteceu nesse intervalo " +
            "(sem Bluetooth, adaptador dormindo ou carro desligado) não foi registrado")
        if (!confirmed && caps.savedAt.isNotEmpty()) s.event("ECU_UNCONFIRMED", "perfil ${m["identificacao_ecu"]}")
        identity.forEach { s.event("ECU_IDENTIFIED", it) }
        identity.clear()
        writePreRoll(s)
        // marcas e publicacao da sessao sob o mesmo bloqueio de mark(): um toque nesse instante ja vai para a sessao
        synchronized(this) {
            attachMarks(s, now)
            recent[s.id] = s
            while (recent.size > 20) recent.remove(recent.keys.first())
            current = s
        }
        var capture: CrankCapture? = null
        val report = try {
            CrankCapture(elm, s, caps, timing(cfg), reconnect = connect, sleep = sleep, full = full != null, dtcSnapshots = true,
                betterProfile = { e ->
                    val c = cache.get(e.protocol, DiscoveryCache.SLOT_FULL, e.ecuSignature) ?: cache.get(e.protocol, DiscoveryCache.SLOT_CRANK, e.ecuSignature)
                    c != null && c.ecu.isNotEmpty() && c.ecu == e.ecuSignature && c.ecu != caps.ecu
                }, goodStart = goodStart, onSpin = { sp, _ -> status(SpinReport.headline(sp)) })
                .also { capture = it }.run(isEnabled, onCycle)
        } finally {
            current = null
            last = s
            lastElm = capture?.currentElm ?: elm
            lastEndNanos = nanoTime()
            lastSessionId = s.id
        }
        onReport(s, report)
        runCatching { prune() }
        return report
    }

    /**
     * Leva as marcacoes feitas antes da gravacao para a sessao: a ainda aberta vira a tentativa (o horario real do
     * toque fica no evento); a ja encerrada fica registrada com o horario real, sem inventar amostras da janela
     * (a vigia anterior, se havia adaptador, esta em amostras.csv como PRE_ROLL).
     */
    @Synchronized
    private fun attachMarks(s: Session, now: Long) {
        for (m in preMarks.filter { it.session == null }) {
            m.session = s
            val ago = (now - m.nanos) / 1_000_000 / 1000.0
            val end = m.endNanos
            if (end == null) {
                val id = s.toggleAttempt() ?: continue
                m.attempt = id
                s.putMeta(mapOf("inicio_real_$id" to Csv.iso(m.wallMs)))
                s.event("ATTEMPT_MARKED_EARLY", "tentativa marcada às ${Csv.iso(m.wallMs)}, $ago s antes do início da gravação " +
                    "(${m.key}); o começo do giro pode não ter amostras")
            } else {
                s.event("ATTEMPT_BEFORE_RECORDING", "partida marcada de ${Csv.iso(m.wallMs)} a ${Csv.iso(m.endWallMs ?: m.wallMs)} " +
                    "(${(end - m.nanos) / 1_000_000 / 1000.0} s, ${m.key}), antes de a gravação abrir: sem leituras da ECU nessa janela; " +
                    "não é RPM zero")
                s.protect("partida marcada antes da gravação (${m.key})")
                val k = metaKey(s, m)
                s.putMeta(mapOf("${k}_inicio" to Csv.iso(m.wallMs), "${k}_fim" to Csv.iso(m.endWallMs ?: m.wallMs), "${k}_marca" to m.key) +
                    (m.outcome?.let { mapOf("${k}_resultado" to it) } ?: emptyMap()))
                m.outcome?.let { s.event("MARK_RESULT", "resultado informado antes de a gravação abrir (${m.key}): $it") }
            }
        }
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
