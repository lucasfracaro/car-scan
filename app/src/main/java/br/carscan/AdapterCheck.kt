package br.carscan

/**
 * Teste do adaptador. Somente comandos de leitura do proprio ELM327 (nada e gravado na memoria dele:
 * nao usa ATPP/AT@3/ATSP salvo) e um pedido OBD padrao (0100). Nao certifica originalidade: aponta sinais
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

    data class Report(
        val idText: String,
        val version: String?,
        val verdict: Verdict,
        val findings: List<String>,
        /** O que o app precisa: comando -> ok. */
        val needs: Map<String, Boolean>,
        val latencyMs: Long?,
    ) {
        val appCompatible: Boolean get() = needs.values.all { it }

        fun lines(): List<String> {
            val out = mutableListOf("Adaptador: $idText")
            out.add(when (verdict) {
                Verdict.STN -> "Chip STN (OBDLink ou similar): não é um ELM327, mas é compatível e costuma ser melhor."
                Verdict.CLONE_CERTAIN -> "É um clone: informa a versão ${version ?: "?"}, que a Elm Electronics nunca lançou."
                Verdict.CLONE_LIKELY -> "Provável clone: recusa comandos que a versão ${version ?: "?"} original aceita."
                Verdict.NO_CLONE_SIGNS -> "Nenhum sinal de clone encontrado (isso não prova que é original: clones bons existem)."
                Verdict.UNKNOWN -> "Não deu para identificar a versão."
            })
            findings.forEach { out.add("  - $it") }
            out.add("Para o Car Scan: " + if (appCompatible) "faz tudo o que o app precisa." else "falta algo importante:")
            needs.filterValues { !it }.keys.forEach { out.add("  - não funcionou: $it") }
            latencyMs?.let { out.add("Tempo de resposta do 0100: $it ms" + if (it > 300) " (lento; a partida terá menos leituras por segundo)" else "") }
            return out
        }
    }

    fun parseVersion(id: String): String? = Regex("v(\\d+\\.\\d+[a-z]?)", RegexOption.IGNORE_CASE).find(id)?.groupValues?.get(1)?.lowercase()

    private fun accepted(lines: List<String>) = lines.isNotEmpty() && lines.none { it.trim() == "?" }

    fun run(elm: Elm327): Report {
        val id = elm.send("ATI", 2000).joinToString(" ").trim()
        val findings = mutableListOf<String>()
        val sti = elm.send("STI", 1000)
        if (accepted(sti) && sti.any { it.uppercase().startsWith("STN") }) {
            return Report(id + " / " + sti.joinToString(" "), parseVersion(id), Verdict.STN, emptyList(), needs(elm), latency(elm))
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
                .filterNot { (cmd, _) -> accepted(elm.send(cmd, 1000)) }
                .map { it.first }
            if (rejected.isNotEmpty()) findings.add("Recusou: ${rejected.joinToString(", ")} (respondeu \"?\").")
            val desc = elm.send("AT@1", 1000).joinToString(" ")
            if (accepted(listOf(desc)) && !desc.uppercase().contains("OBD")) findings.add("Descrição (AT@1) diferente da original: \"$desc\".")
            verdict = if (rejected.isNotEmpty()) Verdict.CLONE_LIKELY else Verdict.NO_CLONE_SIGNS
            if (version.startsWith("2.")) findings.add("Para versões 2.x o teste só confere comandos da série 1.x.")
        }
        return Report(id, version, verdict, findings, needs(elm), latency(elm))
    }

    /** O que o app usa: tensao, protocolo, cabecalho e filtro (sinais Renault), resposta da ECU. */
    private fun needs(elm: Elm327): Map<String, Boolean> {
        val m = LinkedHashMap<String, Boolean>()
        m["ATRV (tensão)"] = elm.adapterVoltage().first.ok
        m["ATDPN (protocolo)"] = accepted(elm.send("ATDPN", 1000))
        if (elm.isCan11) {
            m["ATSH/ATCRA (sinais Renault)"] = Obd.selectRenault(elm)
            Obd.resetHeaders(elm)
        }
        m["0100 (central responde)"] = elm.request("0100", 2000).ok
        return m
    }

    private fun latency(elm: Elm327): Long? {
        val q = elm.request("0100", 2000)
        return if (q.ok) q.latencyMs else null
    }

    private fun versionNumber(v: String): Double {
        val num = v.trimEnd { it.isLetter() }.toDoubleOrNull() ?: 0.0
        val suffix = v.lastOrNull()?.takeIf { it.isLetter() }?.let { (it - 'a' + 1) * 0.001 } ?: 0.0
        return num + suffix
    }
}
