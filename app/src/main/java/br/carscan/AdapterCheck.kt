package br.carscan

/**
 * Teste do adaptador. Somente comandos de leitura do proprio ELM327 (nada e gravado na memoria dele:
 * nao usa ATPP/AT@3/ATSP salvo), um pedido OBD padrao (0100) e, no fim, o ATLP (modo de economia, que nao
 * grava nada: o adaptador acorda com o proximo comando e e reiniciado com ATZ). Nao certifica originalidade: aponta sinais
 * de clone e, principalmente, se o adaptador faz o que o app precisa.
 */
object AdapterCheck {
    /** Versoes que a Elm Electronics lancou. "1.4a" e "1.5" nunca existiram. */
    val GENUINE_VERSIONS = listOf("1.0", "1.0a", "1.1", "1.2", "1.2a", "1.3", "1.3a", "1.4", "1.4b", "2.0", "2.1", "2.2", "2.3")

    /** Comandos de leitura e a versao em que entraram (tabela de comandos AT da Elm Electronics). */
    private val READ_ONLY = listOf(
        "AT@1" to "1.0",   // descricao do dispositivo
        "ATRV" to "1.0",   // tensao
        "ATPPS" to "1.1",  // resumo dos parametros programaveis (so leitura)
        "AT@2" to "1.3",   // identificador do dispositivo
        "ATIGN" to "1.4",  // estado da entrada IgnMon
        "ATRD" to "1.4",   // le o byte guardado
    )

    enum class Verdict { STN, CLONE_CERTAIN, CLONE_LIKELY, NO_CLONE_SIGNS, UNKNOWN }

    /** Resultado do ATLP: nao reconhece, aceitou e voltou a responder, ou aceitou e nao voltou. */
    enum class LowPower { NOT_SUPPORTED, ACCEPTED, NO_WAKE }

    data class Report(
        val idText: String,
        val version: String?,
        val verdict: Verdict,
        val findings: List<String>,
        /** O que o app precisa: comando -> ok. */
        val needs: Map<String, Boolean>,
        /** Mediana do tempo de resposta do 0100. */
        val latencyMs: Long?,
        val latencyP95Ms: Long? = null,
        val latencySamples: Int = 0,
        /** Leitura do ATIGN (entrada IgnMon), so informativa. */
        val ignition: String? = null,
        val lowPower: LowPower? = null,
    ) {
        val appCompatible: Boolean get() = needs.values.all { it }

        fun lines(): List<String> {
            val out = mutableListOf("Adaptador: $idText")
            out.add(when (verdict) {
                Verdict.STN -> "Chip STN (OBDLink ou similar): não é um ELM327, mas é compatível e costuma ser melhor."
                Verdict.CLONE_CERTAIN -> "Firmware não oficial: informa a versão ${version ?: "?"}, que a Elm Electronics nunca lançou " +
                    "(é forte indício de clone, mas o teste não examina o hardware)."
                Verdict.CLONE_LIKELY -> "Provável clone: recusa comandos que a versão ${version ?: "?"} original aceita."
                Verdict.NO_CLONE_SIGNS -> "Nenhum sinal de clone encontrado (isso não prova que é original: clones bons existem)."
                Verdict.UNKNOWN -> "Não deu para identificar a versão."
            })
            findings.forEach { out.add("  - $it") }
            out.add("Para o Car Scan: " + if (appCompatible) "faz tudo o que o app precisa." else "falta algo importante:")
            needs.filterValues { !it }.keys.forEach { out.add("  - não funcionou: $it") }
            latencyMs?.let {
                out.add("Tempo de resposta do 0100: mediana $it ms, p95 ${latencyP95Ms ?: it} ms ($latencySamples pedidos)" +
                    if ((latencyP95Ms ?: it) > 300) " (lento; a partida terá menos leituras por segundo)" else "")
            }
            when (lowPower) {
                LowPower.NOT_SUPPORTED -> out.add("Modo de economia (ATLP): não reconhece. Este adaptador não dorme por comando; " +
                    "com o carro parado por dias, tire-o da tomada ou use um extensor OBD com botão.")
                LowPower.ACCEPTED -> out.add("Modo de economia (ATLP): aceitou e voltou a responder depois. O comando não grava nada. " +
                    "Se a luz apagou por uns 2 s durante o teste, o chip dorme de verdade; o módulo Bluetooth costuma continuar " +
                    "ligado, então a economia na bateria do carro é pequena.")
                LowPower.NO_WAKE -> out.add("Modo de economia (ATLP): aceitou, mas não voltou a responder. Tire e recoloque o " +
                    "adaptador antes de usar (nada foi gravado nele).")
                null -> {}
            }
            ignition?.let { out.add("ATIGN (entrada de ignição do adaptador): $it. Só informativo: muitos adaptadores não ligam esse pino à chave; confira com a chave desligada e ligada antes de confiar.") }
            return out
        }
    }

    fun parseVersion(id: String): String? = Regex("v(\\d+\\.\\d+[a-z]?)", RegexOption.IGNORE_CASE).find(id)?.groupValues?.get(1)?.lowercase()

    /** Aceito = respondeu com prompt, com texto, e sem mensagem de erro ("?", ERROR, STOPPED, NO DATA...). */
    private fun accepted(ex: Exchange) = ex.promptReceived && ex.lines.isNotEmpty() && Elm327.textStatus(ex.lines) == null

    private fun accepted(elm: Elm327, cmd: String) = runCatching { accepted(elm.exchange(cmd, 1000)) }.getOrDefault(false)

    /** [lpWaitMs]: quanto esperar depois do ATLP (o chip entra no modo de economia ~1 s depois do OK). */
    fun run(elm: Elm327, lpWaitMs: Long = 2500): Report = checks(elm).copy(lowPower = lowPower(elm, lpWaitMs))

    /**
     * ATLP por ultimo (depois de tudo o que o app precisa): nao grava nada. Depois da espera, o ATZ acorda e
     * reinicia o adaptador (o modo de economia desfaz as configuracoes da sessao), e o ATRV confere que ele voltou.
     */
    private fun lowPower(elm: Elm327, waitMs: Long): LowPower? = runCatching {
        val ex = elm.exchange("ATLP", 1000)
        if (!accepted(ex) || ex.lines.none { it.trim().uppercase() == "OK" }) return@runCatching LowPower.NOT_SUPPORTED
        Thread.sleep(waitMs)
        runCatching { elm.init() }
        if (elm.adapterVoltage().first.ok) LowPower.ACCEPTED else {
            // o primeiro byte pode so acordar o chip: mais uma tentativa
            runCatching { elm.init() }
            if (elm.adapterVoltage().first.ok) LowPower.ACCEPTED else LowPower.NO_WAKE
        }
    }.getOrNull()

    private fun checks(elm: Elm327): Report {
        val id = elm.send("ATI", 2000).joinToString(" ").trim()
        val findings = mutableListOf<String>()
        val sti = elm.exchange("STI", 1000)
        if (accepted(sti) && sti.lines.any { it.uppercase().startsWith("STN") }) {
            val (med, p95, n) = latency(elm)
            return Report(id + " / " + sti.lines.joinToString(" "), parseVersion(id), Verdict.STN, emptyList(), needs(elm), med, p95, n, ignition(elm))
        }
        val version = parseVersion(id)
        val verdict: Verdict
        if (version == null) {
            verdict = Verdict.UNKNOWN
        } else if (version !in GENUINE_VERSIONS) {
            verdict = Verdict.CLONE_CERTAIN
            findings.add("Versões oficiais: ${GENUINE_VERSIONS.joinToString(", ")}.")
        } else {
            val v = versionNumber(version)
            val rejected = READ_ONLY.filter { (_, since) -> versionNumber(since) <= v }
                .filterNot { (cmd, _) -> accepted(elm, cmd) }
                .map { it.first }
            if (rejected.isNotEmpty()) findings.add("Recusou: ${rejected.joinToString(", ")} (respondeu \"?\").")
            val descEx = elm.exchange("AT@1", 1000)
            val desc = descEx.lines.joinToString(" ")
            if (accepted(descEx) && !desc.uppercase().contains("OBD")) findings.add("Descrição (AT@1) diferente da original: \"$desc\".")
            verdict = if (rejected.isNotEmpty()) Verdict.CLONE_LIKELY else Verdict.NO_CLONE_SIGNS
            if (version.startsWith("2.")) findings.add("Para versões 2.x o teste só confere comandos da série 1.x.")
        }
        val (med, p95, n) = latency(elm)
        return Report(id, version, verdict, findings, needs(elm), med, p95, n, ignition(elm))
    }

    private fun ignition(elm: Elm327): String? = runCatching {
        val ex = elm.exchange("ATIGN", 1000)
        if (accepted(ex)) ex.lines.joinToString(" ") else null
    }.getOrNull()

    /** O que o app usa: tensao, protocolo, cabecalho e filtro (sinais Renault), resposta da ECU. */
    private fun needs(elm: Elm327): Map<String, Boolean> {
        val m = LinkedHashMap<String, Boolean>()
        m["ATRV (tensão)"] = elm.adapterVoltage().first.ok
        val dpn = elm.exchange("ATDPN", 1000)
        m["ATDPN (protocolo)"] = accepted(dpn) && Regex("^A?[0-9A-C]$").matches(dpn.lines.joinToString("").trim().uppercase())
        if (elm.isCan11) {
            m["ATSH/ATCRA (sinais Renault)"] = Obd.selectRenault(elm)
            Obd.resetHeaders(elm)
        }
        m["0100 (central responde)"] = Obd.probeEcu(elm, 2000, if (elm.isCan11) RenaultDuster.RX else null).first == Obd.Probe.ALIVE
        return m
    }

    /** Mediana e p95 do tempo de resposta de ate [n] pedidos 0100 (para no primeiro que falhar). */
    private fun latency(elm: Elm327, n: Int = 10): Triple<Long?, Long?, Int> {
        val l = mutableListOf<Long>()
        repeat(n) {
            val q = elm.request("0100", 2000)
            if (!q.ok) return@repeat
            q.latencyMs?.let { l.add(it) }
        }
        if (l.isEmpty()) return Triple(null, null, 0)
        val s = l.sorted()
        return Triple(s[s.size / 2], s[minOf(s.size - 1, (s.size * 95 + 99) / 100 - 1)], s.size)
    }

    private fun versionNumber(v: String): Double {
        val num = v.trimEnd { it.isLetter() }.toDoubleOrNull() ?: 0.0
        val suffix = v.lastOrNull()?.takeIf { it.isLetter() }?.let { (it - 'a' + 1) * 0.001 } ?: 0.0
        return num + suffix
    }
}
