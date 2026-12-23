package br.carscan

/**
 * Atalhos de leitura que se mostraram validos E mais rapidos nesta conexao (ver [FastRead.measure]).
 * Tudo desligado = um sinal por pedido, esperando o prazo do adaptador, que funciona em qualquer ELM327.
 */
data class ReadSpeed(
    /** O adaptador aceita o numero de respostas esperadas no fim do pedido ("010C1") e nao espera o resto do prazo. */
    val countHint: Boolean = false,
    /** A central aceita ate [FastRead.GROUP] DIDs no mesmo pedido do servico 22. */
    val multiDid: Boolean = false,
    /** O numero de quadros esperados tambem vale (e ajuda) no pedido de varios DIDs. */
    val multiHint: Boolean = false,
    /** Medicao feita com a central respondendo. */
    val measured: Boolean = false,
    val note: String = "",
)

/**
 * Mede, com poucos pedidos de leitura, qual forma de perguntar e a mais rapida neste adaptador e nesta central.
 * Um atalho so entra se TODAS as respostas do teste vierem completas e com o eco certo, e se for pelo menos 10% mais
 * rapido. Clones que nao aceitam respondem "?" ou cortam a resposta, e ai o app continua no modo comum.
 */
object FastRead {
    /** 3 DIDs = 7 bytes, o maximo que cabe num quadro CAN unico de pedido. */
    const val GROUP = 3
    private const val SAMPLES = 6
    private const val GAIN = 0.9

    private class Lap(val ok: Boolean, val nsPerSignal: Double)

    /** Deixa o cabecalho em 7E0/7E8. Lanca IOException se o Bluetooth cair. */
    fun measure(elm: Elm327, timeoutMs: Long = 1000): ReadSpeed {
        elm.speed = ReadSpeed()
        if (!elm.isCan11) return done(elm, ReadSpeed(measured = true, note = "leitura comum: atalhos só em CAN 11 bits"))
        if (!Obd.selectRenault(elm)) return done(elm, ReadSpeed(measured = true, note = "leitura comum: o adaptador não confirmou o cabeçalho 7E0"))

        // aprende o tamanho da resposta de cada DID (necessario para separar varios no mesmo pedido)
        val lengths = LinkedHashMap<String, Int>()
        var tried = 0
        for (did in Discovery.CRANK_DIDS) {
            if (lengths.size == SAMPLES || (tried >= 3 && lengths.isEmpty())) break
            tried++
            val r = Obd.queryRenault(elm, did, timeoutMs)
            check(r.query)
            if (r.status == QueryStatus.OK) lengths[did] = Obd.didLength(r)
        }
        val dids = lengths.keys.toList()
        val singles = if (dids.size >= GROUP) dids.map { "22$it" } else {
            listOf("010C", "0105", "010F").filter { c -> elm.request(c, timeoutMs, RenaultDuster.RX).also(::check).ok }
        }
        if (singles.isEmpty()) return done(elm, ReadSpeed(note = "não medida: a central não respondeu"))

        val plain = lap(singles.size) { singles.map { elm.request(it, timeoutMs, RenaultDuster.RX) to it } }
        val hinted = lap(singles.size) { singles.map { elm.request(it, timeoutMs, RenaultDuster.RX, frames = 1, retryPlain = false) to it } }
        val countHint = plain.ok && hinted.ok && hinted.nsPerSignal < plain.nsPerSignal * GAIN
        var best = if (countHint) hinted.nsPerSignal else plain.nsPerSignal

        var multi = false
        var multiHint = false
        if (dids.size >= GROUP) {
            val groups = dids.chunked(GROUP).filter { it.size == GROUP }
            fun multiLap(hint: Boolean): Lap {
                val t0 = elm.nowNanos()
                for (g in groups) {
                    val rs = Obd.queryRenaultMulti(elm, g, lengths, timeoutMs, hint, retryPlain = false) ?: return Lap(false, 0.0)
                    rs.forEach { check(it.query) }
                }
                return Lap(true, (elm.nowNanos() - t0).toDouble() / (groups.size * GROUP))
            }
            val m = multiLap(false)
            if (m.ok) {
                val h = multiLap(true)
                multiHint = h.ok && h.nsPerSignal < m.nsPerSignal * GAIN
                val t = if (multiHint) h.nsPerSignal else m.nsPerSignal
                multi = t < best * GAIN
                if (multi) best = t else multiHint = false
            }
        }
        fun ms(ns: Double) = Math.round(ns / 1e6)
        val how = listOfNotNull("sem espera extra".takeIf { countHint }, "$GROUP sinais por pedido".takeIf { multi })
        val note = if (how.isEmpty()) "leitura comum, ${ms(plain.nsPerSignal)} ms por sinal (este adaptador ou a central não aceitou os atalhos, ou eles não ajudaram)"
            else "leitura rápida (${how.joinToString(", ")}): ${ms(best)} ms por sinal, antes ${ms(plain.nsPerSignal)} ms"
        return done(elm, ReadSpeed(countHint, multi, multiHint, true, note))
    }

    private fun done(elm: Elm327, s: ReadSpeed): ReadSpeed { elm.speed = s; return s }

    private fun check(q: QueryResult) {
        if (q.status == QueryStatus.TRANSPORT_ERROR) throw java.io.IOException(q.error ?: "Bluetooth")
    }

    /** Uma volta de pedidos simples; so e valida se todos ecoarem o servico e o PID/DID pedidos. */
    private fun lap(n: Int, run: () -> List<Pair<QueryResult, String>>): Lap {
        val res = run()
        res.forEach { check(it.first) }
        val ok = res.all { (q, cmd) ->
            val d = q.responses[RenaultDuster.RX].orEmpty()
            val echo = cmd.drop(2).chunked(2).map { it.toInt(16) }
            q.ok && d.size > echo.size + 1 && d.subList(1, 1 + echo.size) == echo
        }
        val ns = res.sumOf { (q, _) -> q.exchange?.let { it.finishedNanos - it.startedNanos } ?: 0L }
        return Lap(ok, ns.toDouble() / n)
    }
}
