package br.carscan

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Leitura rapida (atalhos medidos) e modo Renault como leitura completa por prioridade. */
class FastReadTest {
    @get:Rule val tmp = TemporaryFolder()

    /**
     * Central e adaptador com tempo: cada pedido custa [answerMs]; sem o numero de respostas, mais [waitMs] de espera.
     * [hint]/[multi] = o que o adaptador/central aceitam; [cut] = clone que conta errado e corta respostas longas.
     */
    private class Car(val hint: Boolean, val multi: Boolean, val cut: Boolean = false, val answerMs: Long = 2, val waitMs: Long = 8,
                      val rpm: () -> Double = { 800.0 }, val sync: () -> Int = { 1 }) {
        fun payload(did: String): List<Int> {
            if (did == "2016" || did == "2014") return listOf(sync())
            val bytes = RenaultDuster.BY_DID.getValue(did).maxOf { (it.bix + it.len + 7) / 8 }
            return List(bytes) { did.takeLast(2).toInt(16) }
        }

        operator fun invoke(cmd: String): String {
            Thread.sleep(answerMs)
            val counted = cmd.length % 2 == 1
            if (counted && !hint) return "?"
            val body = if (counted) cmd.dropLast(1) else cmd
            if (!counted) Thread.sleep(waitMs)
            val bytes = when {
                body == "010C" -> (rpm() * 4).toInt().let { listOf(0x41, 0x0C, it shr 8, it and 0xFF) }
                body == "0105" -> listOf(0x41, 0x05, 0x82)
                body.startsWith("22") -> {
                    val dids = body.drop(2).chunked(4)
                    when {
                        dids.any { it !in RenaultDuster.BY_DID } -> listOf(0x7F, 0x22, 0x31)
                        dids.size > 1 && !multi -> listOf(0x7F, 0x22, 0x13)
                        else -> listOf(0x62) + dids.flatMap { d -> listOf(d.take(2).toInt(16), d.drop(2).toInt(16)) + payload(d) }
                    }
                }
                else -> return "NO DATA"
            }
            val lines = frames(bytes)
            return (if (counted && cut) lines.take(1) else lines).joinToString("\r")
        }

        private fun frames(b: List<Int>): List<String> {
            fun hex(l: List<Int>) = l.joinToString(" ") { "%02X".format(it) }
            if (b.size <= 7) return listOf("7E8 " + hex(listOf(b.size) + b))
            return listOf("7E8 " + hex(listOf(0x10 or (b.size shr 8), b.size and 0xFF) + b.take(6))) +
                b.drop(6).chunked(7).mapIndexed { i, c -> "7E8 " + hex(listOf(0x20 or ((i + 1) and 0xF)) + c) }
        }
    }

    private fun session(c: Capabilities) = SessionStore(tmp.newFolder()).start("renault", CrankProfile.columns(c, full = true), emptyMap())

    @Test fun usesBothShortcutsWhenTheyWorkAndAreFaster() {
        val (_, elm) = connectedElm(Car(hint = true, multi = true)::invoke)
        val s = FastRead.measure(elm)
        assertTrue(s.note, s.measured && s.countHint && s.multiDid && s.multiHint)
        val lens = mapOf("2016" to 1, "2005" to 2, "2162" to 2)
        val rs = Obd.queryRenaultMulti(elm, lens.keys.toList(), lens)!!
        assertEquals(listOf("2016", "2005", "2162"), rs.map { it.did })
        for (r in rs) assertEquals(Obd.queryRenault(elm, r.did).values, r.values)
    }

    @Test fun adapterThatRejectsTheCountStaysOnPlainRequests() {
        val (fake, elm) = connectedElm(Car(hint = false, multi = false)::invoke)
        val s = FastRead.measure(elm)
        assertTrue(s.measured)
        assertFalse(s.countHint || s.multiDid)
        fake.commands.clear()
        assertEquals(QueryStatus.OK, Obd.queryRenault(elm, "2016").status)
        assertEquals(listOf("222016"), fake.commands)
    }

    @Test fun cloneThatCutsLongAnswersDoesNotUseTheCountOnThem() {
        val (_, elm) = connectedElm(Car(hint = true, multi = true, cut = true)::invoke)
        val s = FastRead.measure(elm)
        assertFalse(s.multiHint)
        val lens = mapOf("2016" to 1, "2005" to 2, "2162" to 2)
        assertNotNull(Obd.queryRenaultMulti(elm, lens.keys.toList(), lens))
    }

    @Test fun countIsNeverSentWithoutTheInjectionHeader() {
        val (fake, elm) = connectedElm(Car(hint = true, multi = true)::invoke)
        FastRead.measure(elm)
        Obd.resetHeaders(elm)
        fake.commands.clear()
        Obd.queryPid(elm, 0x0C)
        assertEquals(listOf("010C"), fake.commands)
    }

    @Test fun pendingAnswerIsRepeatedWithoutTheCount() {
        val (fake, elm) = connectedElm { c -> if (c == "2220161") "7E8 03 7F 22 78" else "7E8 03 7F 22 78\r7E8 04 62 20 16 01" }
        Obd.selectRenault(elm)
        elm.speed = ReadSpeed(countHint = true)
        assertEquals(QueryStatus.OK, Obd.queryRenault(elm, "2016").status)
        fake.commands.clear()
        Obd.queryRenault(elm, "2016")
        assertEquals("aprendeu a pedir sem o atalho", listOf("222016"), fake.commands)
    }

    @Test fun multiAnswerWithAnotherSizeOrOrderIsRejected() {
        val lens = mapOf("2016" to 1, "2014" to 1)
        for (bad in listOf(FakeElm.can("7E8", 0x62, 0x20, 0x16, 1), FakeElm.can("7E8", 0x62, 0x20, 0x14, 1, 0x20, 0x16, 1), "NO DATA")) {
            val (_, elm) = connectedElm { bad }
            assertNull(bad, Obd.queryRenaultMulti(elm, listOf("2016", "2014"), lens))
        }
    }

    private val all = RenaultDuster.BY_DID.keys.toList()

    @Test fun completeReadingFillsEveryColumnFastAndRepeatsWhatChanges() {
        val (_, elm) = connectedElm(Car(hint = true, multi = true, answerMs = 1, waitMs = 3)::invoke)
        FastRead.measure(elm)
        val c = caps(all, setOf(0x0C, 0x05))
        val s = session(c)
        val cap = CrankCapture(elm, s, c, FAST, complete = true)
        cap.run(untilRows(s, 120))
        val rows = wideRows(s.dir)
        for (col in s.columns) assertTrue("${col.id} nunca lido", rows.any { it["${col.id}_status"] == "OK" })
        val first = rows.take(55)
        assertTrue("tabela completa em 55 linhas", s.columns.all { col -> first.any { it["${col.id}_status"] == "OK" } })
        assertTrue("RPM em toda linha", rows.all { it["rpm_status"] == "OK" })
        val sync = rows.sampled("did_2016_0_8").size
        val static = rows.sampled("did_2457_0_16").size
        assertTrue("sincronismo $sync x batente $static", sync > 4 * static)
        assertFalse(cap.table().contains("..."))
    }

    @Test fun completeReadingWorksWithTheEngineOffAndNarrowsOnlyWhileCranking() {
        // motor parado: a central repete a ultima rotacao (283 rpm) com o sincronismo em 0
        val start = System.nanoTime()
        val girando = { (System.nanoTime() - start) / 1_000_000 in 1200..2400 }
        val (_, elm) = connectedElm(Car(hint = true, multi = false, answerMs = 1, waitMs = 3, rpm = { 283.0 }, sync = { if (girando()) 1 else 0 })::invoke)
        elm.speed = ReadSpeed(countHint = true, measured = true)
        Obd.selectRenault(elm)
        val c = caps(all)
        val s = session(c)
        CrankCapture(elm, s, c, FAST, complete = true).run({ (System.nanoTime() - start) / 1_000_000 < 3200 })
        val sw = csv(s.dir, "eventos.csv").filter { it[2] == "PROFILE_SWITCH" }.map { it[4] }
        assertEquals(sw.toString(), 2, sw.size)
        assertTrue(sw[0].startsWith("perfil de partida"))
        assertTrue(sw[1].startsWith("perfil completo"))
    }

    @Test fun markedCrankInRenaultModeReadsOnlyCrankSignals() {
        val (_, elm) = connectedElm(Car(hint = true, multi = true, answerMs = 1, waitMs = 1)::invoke)
        FastRead.measure(elm)
        val c = caps(all)
        val s = session(c)
        s.toggleAttempt()
        val r = CrankCapture(elm, s, c, FAST, complete = true).run(untilRows(s, 60))
        val seen = longRows(s.dir).map { it.getValue("sinal") }.filter { it.startsWith("did_") }.map { it.split("_")[1] }.toSet()
        assertTrue(seen.toString(), seen.isNotEmpty() && Discovery.CRANK_DIDS.containsAll(seen))
        assertTrue(r.attemptCoverage.getValue("T1").getValue("2016").first > 0)
    }

    @Test fun repeatedMultiFailureGoesBackToOneSignalPerRequest() {
        val car = Car(hint = true, multi = false, answerMs = 1, waitMs = 1)
        val (_, elm) = connectedElm(car::invoke)
        Obd.selectRenault(elm)
        elm.speed = ReadSpeed(countHint = true, multiDid = true, measured = true)
        val c = caps(all)
        val s = session(c)
        CrankCapture(elm, s, c, FAST, complete = true).run(untilRows(s, 60))
        assertFalse(elm.speed.multiDid)
        assertTrue(longRows(s.dir).filter { it["sinal"]!!.startsWith("did_") }.all { it["status"] == "OK" })
    }

    @Test fun stoppedScanIsMarkedAborted() {
        val (_, elm) = connectedElm(Car(hint = false, multi = false, answerMs = 0, waitMs = 0)::invoke)
        var n = 0
        val c = Discovery.run(elm, full = true, keepGoing = { n++ < 5 })
        assertTrue(c.aborted)
        assertEquals(5, c.dids.size)
    }
}
