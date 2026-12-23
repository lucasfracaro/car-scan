package br.carscan

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Giro reconhecido sozinho, foco na partida, falhas na hora e comparacao com a partida boa. */
class SpinTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Passos de 100 ms: (rpm, sincronismo, bomba). Devolve os giros terminados. */
    private fun play(w: SpinWatch, vararg steps: Triple<Int, Double, Int>): List<Spin> {
        var ms = 0L
        val out = mutableListOf<Spin>()
        for ((n, rpm, state) in steps) repeat(n) {
            ms += 100
            w.did(ms, "2016", if (state > 0) 1.0 else 0.0)
            w.did(ms, "2014", if (state > 0) 1.0 else 0.0)
            w.did(ms, "281C", if (state == 2) 1.0 else 0.0)
            w.rpm(ms, rpm)
            w.update(ms, null, false)?.let { out.add(it) }
        }
        return out
    }

    @Test fun failedSpinLikeTheRecordedOnes() {
        val s = play(SpinWatch(), Triple(20, 283.25, 0), Triple(35, 267.0, 1), Triple(20, 173.75, 0)).single()
        assertEquals(SpinEnd.NOT_STARTED, s.end)
        assertEquals("0", s.seen["281C"])
        assertEquals("a rotação repetida depois do giro não conta", 267.0, s.rpmMin!!, 0.0)
        assertTrue(SpinReport.headline(s).contains("sinal da bomba ficou em 0, não pegou"))
    }

    @Test fun goodStartAndEngineShutdownAreNotFailures() {
        val r = play(SpinWatch(), Triple(20, 248.25, 0), Triple(8, 248.0, 2), Triple(60, 900.0, 2), Triple(3, 300.0, 2), Triple(30, 210.0, 0))
        assertEquals(listOf(SpinEnd.STARTED), r.map { it.end })
        assertEquals("1", r[0].seen["281C"])
    }

    @Test fun engineThatFiresAndDiesDidNotStart() {
        val r = play(SpinWatch(), Triple(10, 0.0, 0), Triple(10, 260.0, 2), Triple(5, 700.0, 2), Triple(20, 100.0, 0))
        assertEquals(listOf(SpinEnd.NOT_STARTED), r.map { it.end })
        assertEquals(700.0, r[0].rpmMax!!, 0.0)
    }

    @Test fun staleHighRpmDoesNotHideTheNextSpin() {
        val r = play(SpinWatch(), Triple(20, 850.0, 0), Triple(2, 850.0, 1), Triple(20, 260.0, 1), Triple(10, 260.0, 0))
        assertEquals(listOf(SpinEnd.NOT_STARTED), r.map { it.end })
    }

    @Test fun comparisonNamesWhatChangedAndStaysCareful() {
        val good = GoodStart(File(tmp.root, "boa.properties"))
        val base = Spin("G1", 0, 1000, SpinEnd.STARTED, null, 248.0, 900.0, 10.7, 10.5, mapOf("2016" to "1", "2014" to "1", "281C" to "1", "202D" to "0"))
        assertNull(good.get("X"))
        good.save("X", "2026-12-21T13:28:35.000-03:00", base)
        assertNull("outra central não serve de referência", good.get("Y"))
        val bad = base.copy(end = SpinEnd.NOT_STARTED, minEcuVolts = 8.95, seen = base.seen + mapOf("281C" to "0", "202D" to "1"))
        val t = SpinReport.lines(bad, good.get("X")).joinToString("\n")
        assertTrue(t, t.contains("partida boa de 2026-12-21 13:28") && t.contains("sinal da bomba era 1, agora 0"))
        assertTrue(t, t.contains("imobilizador (a confirmar) era 0, agora 1") && t.contains("falhas da UCH"))
        assertTrue(t, t.contains("tensão da central caiu a 8,95 V") && t.contains("não um diagnóstico"))
        assertTrue(SpinReport.lines(bad, null).any { it.contains("Ainda não há partida boa") })
        assertTrue(SpinReport.headline(bad.copy(seen = mapOf("2016" to "1"))).contains("sinal da bomba não lido"))
    }

    /** Carro completo: parado, gira de [from] a [to] ms e, se [starts], pega. */
    private fun car(t0: Long, from: Int, to: Int, starts: Boolean, uch: String): (String) -> String = { c ->
        Thread.sleep(2)
        val ms = (System.nanoTime() - t0) / 1_000_000
        val spin = ms in from..to
        val run = starts && ms > to
        val on = if (spin || run) 1 else 0
        when (c) {
            "010C" -> FakeElm.rpm(if (run) 850.0 else 262.0)
            "03" -> FakeElm.can("7E8", 0x43, 1, 0x03, 0x35)
            "07" -> FakeElm.can("7E8", 0x47, 0)
            "17FF00" -> uch
            "222016", "222014" -> FakeElm.can("7E8", 0x62, 0x20, c.takeLast(2).toInt(16), on)
            "22281C" -> FakeElm.can("7E8", 0x62, 0x28, 0x1C, if (starts) on else 0)
            "222161" -> FakeElm.can("7E8", 0x62, 0x21, 0x61, on)
            "222005" -> FakeElm.can("7E8", 0x62, 0x20, 0x05, 0x04, if (spin) 0x50 else 0xC4)
            else -> "NO DATA"
        }
    }

    private fun capture(uch: String, starts: Boolean, good: GoodStart, seen: MutableList<List<String>>): Triple<Session, CrankReport, FakeElm> {
        val t0 = System.nanoTime()
        val (fake, elm) = connectedElm(car(t0, 1500, 2700, starts, uch))
        Obd.selectRenault(elm)
        elm.speed = ReadSpeed(measured = true)
        val c = caps(listOf("2016", "2014", "281C", "2161", "2005"))
        val s = SessionStore(tmp.newFolder()).start("renault", CrankProfile.columns(c, full = true), emptyMap())
        val r = CrankCapture(elm, s, c, FAST, complete = true, dtcSnapshots = true, goodStart = good, onSpin = { _, l -> seen.add(l) })
            .run({ (System.nanoTime() - t0) / 1_000_000 < 5600 })
        return Triple(s, r, fake)
    }

    @Test fun unmarkedFailureReadsFaultsAtOnceAndReturnsToTheInjection() {
        val texts = mutableListOf<List<String>>()
        val (s, r, fake) = capture(FakeElm.can("765", 0x57, 1, 0x92, 0x11, 0x60), false, GoodStart(File(tmp.root, "b")), texts)
        val spin = csv(s.dir, "eventos.csv").first { it[2] == "SPIN_RESULT" }
        val faults = csv(s.dir, "falhas.csv").drop(1).filter { it[2] == "falha_G1" }
        assertTrue(faults.map { it[3] }.toString(), faults.map { it[3] }.containsAll(listOf("03", "07", "UCH 17FF00")))
        assertTrue("falhas lidas em menos de 2 s", faults.first { it[3] == "UCH 17FF00" }[1].toLong() - spin[1].toLong() < 2000)
        assertTrue(texts.last().toString(), texts.last().last().contains("injeção: P0335") && texts.last().last().contains("UCH: B1211"))
        assertTrue(r.summary().any { it.startsWith("Giro G1") })
        assertTrue(props(s.dir).getProperty("protegida").contains("giro G1"))
        val i = fake.commands.lastIndexOf("ATSH745")
        assertTrue(fake.commands.drop(i).contains("ATSH7E0"))
        assertFalse("nunca apaga falhas nem abre sessão", fake.commands.any { it == "04" || it.startsWith("10") || it.startsWith("14") })
        // durante o giro so o essencial
        val during = longRows(s.dir).filter { it["ms"]!!.toLong() in 1900..2600 }.map { it["sinal"]!! }.toSet()
        assertFalse(during.toString(), during.any { it.contains("2161") || it == "temp_agua" })
        assertTrue(during.any { it.contains("281C") } && "rpm" in during)
    }

    @Test fun silentUchIsReportedAsNoAnswer() {
        val texts = mutableListOf<List<String>>()
        capture("NO DATA", false, GoodStart(File(tmp.root, "b")), texts)
        assertTrue(texts.last().toString(), texts.last().last().contains("imobilizador/UCH: sem resposta"))
    }

    @Test fun startThatWorksBecomesTheReference() {
        val good = GoodStart(File(tmp.root, "b"))
        val (s, _, fake) = capture("NO DATA", true, good, mutableListOf())
        assertEquals("1", good.get("7E8:4100BE3EB811")!!.seen["281C"])
        assertFalse(fake.commands.contains("ATSH745"))
        assertNull(props(s.dir).getProperty("protegida"))
    }
}
