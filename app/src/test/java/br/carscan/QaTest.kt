package br.carscan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Matriz do relatório de QA v0.1.4 (Q01–Q24, os casos que dá para simular sem hardware). */
class QaTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun did(d: String, vararg payload: Int) =
        FakeElm.can("7E8", 0x62, d.substring(0, 2).toInt(16), d.substring(2).toInt(16), *payload)

    private fun capture(elm: Elm327, dids: List<String> = emptyList(), clock: Clock = Clock.SYSTEM,
                        timing: CrankTiming = FAST, reconnect: (() -> Elm327?)? = null, sleep: (Long) -> Unit = { Thread.sleep(it) }): Pair<Session, CrankCapture> {
        val c = caps(dids)
        val s = SessionStore(tmp.root, clock).start("partida", CrankProfile.columns(c))
        return s to CrankCapture(elm, s, c, timing, reconnect, sleep)
    }

    private fun events(s: Session) = csv(s.dir, "eventos.csv").drop(1).map { it[2] }

    @Test fun q01_rpmNoDataButEcuAnswers0100IsNotSilence() {
        val (_, elm) = connectedElm { cmd -> when (cmd) { "010C" -> "NO DATA"; "0100" -> "7E8 06 41 00 BE 3E B8 11"; else -> "NO DATA" } }
        val (s, cap) = capture(elm)
        val r = cap.run(untilRows(s, 8))
        val ev = events(s)
        assertFalse(ev.toString(), "ECU_SILENT" in ev)
        assertTrue(ev.toString(), "RPM_UNAVAILABLE" in ev)
        assertTrue(r.silences.isEmpty())
    }

    @Test fun q02_negativeResponseProvesEcuIsAlive() {
        val (_, elm) = connectedElm { cmd -> if (cmd == "010C") FakeElm.can("7E8", 0x7F, 0x01, 0x12) else "NO DATA" }
        val (s, cap) = capture(elm)
        val r = cap.run(untilRows(s, 6))
        assertTrue(r.silences.isEmpty())
        assertTrue(longRows(s.dir).any { it["sinal"] == "rpm" && it["status"] == "NEGATIVE_RESPONSE" && it["erro"] == "NRC 0x12" })
    }

    @Test fun q04_lateResponseIsDiscardedNotGivenToNextCommand() {
        var n = 0
        val (_, elm) = connectedElm { cmd ->
            if (cmd != "010C") null
            else if (n++ == 0) "DELAY:150:" + FakeElm.rpm(4000.0)   // chega depois do prazo de 50 ms
            else FakeElm.rpm(800.0)
        }
        val first = Obd.queryPid(elm, 0x0C, timeoutMs = 50)
        assertEquals(QueryStatus.TIMEOUT, first.status)
        Thread.sleep(200)
        val second = Obd.queryPid(elm, 0x0C, timeoutMs = 500)
        assertEquals(QueryStatus.OK, second.status)
        assertEquals(800.0, second.reading!!.value)
        assertTrue(second.query.error, second.query.error!!.contains("descartado") && second.query.error!!.contains("3E 80"))
    }

    @Test fun q06_truncatedSingleFrameIsNotDecoded() {
        val (_, elm) = connectedElm { "7E8 07 41 0C 03 70" }
        val r = Obd.queryPid(elm, 0x0C)
        assertEquals(QueryStatus.PARSE_ERROR, r.status)
        assertNull(r.reading)
        assertTrue(r.query.error!!.contains("truncado"))
    }

    @Test fun q07_isoTpSequenceIsValidated() {
        val (_, elm) = connectedElm { cmd ->
            when (cmd) {
                "0902" -> "7E8 10 14 49 02 01 56 46 31\r7E8 21 41 41 41 41 41 41 41\r7E8 22 41 41 41 41 41 41 41"
                "0904" -> "7E8 10 14 49 04 01 41 41 41\r7E8 22 41 41 41 41 41 41 41\r7E8 21 41 41 41 41 41 41 41"
                "0906" -> "7E8 10 14 49 06 01 41 41 41\r7E8 21 41 41 41 41 41 41 41"
                else -> "NO DATA"
            }
        }
        assertEquals("VF1AAAAAAAAAAAAAA", Obd.readVin(elm))
        val outOfOrder = elm.request("0904")
        assertEquals(QueryStatus.PARSE_ERROR, outOfOrder.status)
        assertTrue(outOfOrder.error!!.contains("fora de ordem"))
        val missing = elm.request("0906")
        assertEquals(QueryStatus.PARSE_ERROR, missing.status)
        assertTrue(missing.error!!.contains("truncada"))
    }

    @Test fun q08_twoEcusAnsweringAreNotMixed() {
        val (_, elm) = connectedElm { cmd -> if (cmd == "010C") FakeElm.can("7E9", 0x41, 0x0C, 0x00, 0x00) + "\r" + FakeElm.rpm(800.0) else "NO DATA" }
        val r = Obd.queryPid(elm, 0x0C, expectedRx = "7E8")
        assertEquals(800.0, r.reading!!.value)
        val only7e9 = connectedElm { FakeElm.can("7E9", 0x41, 0x0C, 0x00, 0x00) }.second
        assertEquals(QueryStatus.NO_DATA, Obd.queryPid(only7e9, 0x0C, expectedRx = "7E8").status)
    }

    @Test fun q09_shortDidAnswerIsNotSupportInDiscovery() {
        val (_, elm) = connectedElm { cmd -> if (cmd == "222162") did("2162", 0x00) else if (cmd == "222016") did("2016", 0x01) else "NO DATA" }
        val c = Discovery.run(elm, timeoutMs = 50)
        assertEquals(listOf("2016"), c.dids)
        assertTrue(c.failed["2162"]!!.startsWith("PARSE_ERROR"))
    }

    @Test fun q10_voltageWithoutPromptIsNotUsed() {
        val (_, elm) = connectedElm { null }
        val fake = FakeElm { if (it == "ATRV") "RAW:8.70V" else FakeElm.init(it) }
        val e = fake.elm()
        val (q, v) = e.adapterVoltage(timeoutMs = 50)
        assertEquals(QueryStatus.TIMEOUT, q.status)
        assertNull(v)
        assertTrue(q.error!!.contains("8.7"))
        assertTrue(elm.adapterVoltage().second != null)
    }

    @Test fun q11_requestCrossingTheMarkIsFlaggedAndExcluded() {
        lateinit var s: Session
        var n = 0
        val (_, elm) = connectedElm { cmd ->
            if (cmd == "010C") { n++; if (n == 3 || n == 6) s.toggleAttempt(); FakeElm.rpm(0.0) } else "NO DATA"
        }
        val pair = capture(elm)
        s = pair.first
        val r = pair.second.run(untilRows(s, 8))
        assertEquals(2, r.rpm.count { it.boundary })
        assertTrue(longRows(s.dir).count { it["qualidade"] == "FRONTEIRA_TENTATIVA" } >= 2)
        assertTrue(r.summary().joinToString("\n").contains("cruzaram o início/fim"))
    }

    @Test fun q12_zeroOnlyAtStartThenMissingIsInsufficient() {
        var n = 0
        val (_, elm) = connectedElm { cmd -> if (cmd == "010C") (if (n++ < 2) FakeElm.rpm(0.0) else "NO DATA") else if (cmd == "0100") "7E8 06 41 00 BE 3E B8 11" else "NO DATA" }
        val (s, cap) = capture(elm, clock = StepClock(100))
        s.toggleAttempt()
        val text = cap.run(untilRows(s, 12)).summary().joinToString("\n")
        assertTrue(text, text.contains("Evidência insuficiente"))
        assertFalse(text, text.contains("RPM válida igual a 0 durante"))
    }

    @Test fun q13_twoAttemptsHaveIndependentVoltage() {
        var v = 12.4
        val fake = FakeElm { cmd -> if (cmd == "ATRV") "%.1fV".format(java.util.Locale.US, v) else if (cmd.startsWith("AT")) FakeElm.init(cmd) else FakeElm.rpm(200.0) }
        val elm = fake.elm().also { it.init() }
        val (s, cap) = capture(elm, clock = StepClock(60), timing = FAST)
        var cycle = 0
        val r = cap.run(untilRows(s, 12)) {
            cycle++
            when (cycle) { 1 -> { v = 8.9; s.toggleAttempt() }; 5 -> { s.toggleAttempt() }; 6 -> { v = 11.5; s.toggleAttempt() }; 10 -> s.toggleAttempt() }
        }
        val text = r.summary().joinToString("\n")
        val t1 = text.substringAfter("Tentativa T1").substringBefore("Tentativa T2")
        val t2 = text.substringAfter("Tentativa T2")
        assertTrue(t1, t1.contains("8.90 V") && t1.contains("abaixo de 9.60 V"))
        assertTrue(t2, t2.contains("11.50 V") && !t2.contains("abaixo"))
    }

    @Test fun q15_worseDiscoveryDoesNotReplaceGoodCacheAndCatalogChangeInvalidates() {
        val cache = DiscoveryCache(File(tmp.root, "c.properties"))
        val good = Capabilities("6", setOf(0x0C, 0x42), listOf("2016", "2005"), emptyMap(), null, "a")
        assertTrue(cache.save(good))
        assertFalse(cache.save(good.copy(dids = emptyList(), savedAt = "b", aborted = true)))
        assertEquals(good, cache.get("6"))
        cache.save(good.copy(catalog = "outro"), force = true)
        assertNull(cache.get("6"))
    }

    @Test fun q16_deadSocketWithoutErrorBecomesTransportError() {
        val (fake, elm) = connectedElm { FakeElm.rpm(800.0) }
        fake.mute = true
        val statuses = (1..6).map { Obd.queryPid(elm, 0x0C, timeoutMs = 30).status }
        assertTrue(statuses.toString(), QueryStatus.TRANSPORT_ERROR in statuses)
    }

    @Test fun q18_stopDuringReconnectBackoffCancelsReconnect() {
        lateinit var fake: FakeElm
        val pair = connectedElm { cmd -> if (cmd == "010C") fake.disconnected = true; FakeElm.rpm(0.0) }
        fake = pair.first
        var running = true
        var reconnectCalls = 0
        val (s, cap) = capture(pair.second, timing = FAST.copy(reconnectDelaysMs = listOf(5000, 5000)),
            reconnect = { reconnectCalls++; null }, sleep = { running = false })
        val r = cap.run({ running })
        assertEquals(0, reconnectCalls)
        assertEquals(Session.STATUS_COMPLETE, props(s.dir).getProperty("status"))
        assertEquals("parado pelo usuário", r.endReason)
    }

    @Test fun q22_dtcSnapshotIsSavedPerModuleWithoutClearing() {
        val (fake, elm) = connectedElm { cmd ->
            when (cmd) {
                "03" -> FakeElm.can("7E8", 0x43, 0x01, 0x03, 0x35)
                "07" -> FakeElm.can("7E8", 0x47, 0x00)
                "0101" -> FakeElm.can("7E8", 0x41, 0x01, 0x81, 0x07, 0x65, 0x00)
                "010C" -> FakeElm.rpm(800.0)  // falhas so com o motor funcionando estavel
                else -> "NO DATA"
            }
        }
        val c = caps(emptyList())
        val s = SessionStore(tmp.root, StepClock(200)).start("partida", CrankProfile.columns(c))
        CrankCapture(elm, s, c, FAST, dtcSnapshots = true).run(untilRows(s, 60))
        val rows = csv(s.dir, "falhas.csv").drop(1)
        assertTrue(rows.toString(), rows.any { it[2] == "inicio" && it[3] == "03" && it[4] == "7E8" && it[6] == "P0335" })
        assertTrue(rows.any { it[2] == "inicio" && it[3] == "0A" && it[5] == "NO_DATA" })
        assertTrue(rows.any { it[3] == "0101" && it[6].contains("MIL acesa") })
        assertTrue(rows.any { it[2] == "fim" })
        assertFalse("nunca envia modo 04", fake.commands.contains("04"))
        assertTrue(File(s.dir, "resumo.txt").readText().contains("Resumo:"))
    }

    @Test fun q23_protocolAndInitAreValidated() {
        val fake = FakeElm { cmd -> when (cmd) { "ATDPN" -> "AA"; "ATAT1" -> "?"; else -> FakeElm.init(cmd) } }
        val e = fake.elm(); e.init()
        assertEquals("A", e.protocol)
        assertFalse(e.isCan11)
        assertTrue(e.initIssues.toString(), e.initIssues.any { it.startsWith("ATAT1") })
        val c = Discovery.run(e, timeoutMs = 30)
        assertTrue(c.dids.isEmpty())
        assertTrue(c.failed["DIDs"]!!.contains("não é CAN 11 bits"))
    }

    @Test fun q24_ecuVoltageTestedDirectlyWhenNotInBitmap() {
        val (_, elm) = connectedElm { cmd -> if (cmd == "0142") FakeElm.can("7E8", 0x41, 0x42, 0x2E, 0xE0) else "NO DATA" }
        assertTrue(0x42 in Discovery.run(elm, timeoutMs = 50).pids)
    }

    @Test fun fullProfileReadsEverySupportedPidAndDid() {
        val c = Capabilities("6", setOf(0x0C, 0x05, 0x0B, 0x11, 0x0F), listOf("2016", "2030"), emptyMap(), null, "x")
        val keys = CrankProfile.channels(c, full = true).map { it.key }
        assertTrue(keys.containsAll(listOf("010B", "0111", "2030")))
        assertFalse("010C não é secundário", "010C" in keys)
        assertTrue(CrankProfile.columns(c, full = true).any { it.id == "pid_010B" })
    }
}
