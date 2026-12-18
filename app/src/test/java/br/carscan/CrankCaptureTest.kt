package br.carscan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Testes T01–T07 e T13 do relatório, com um ELM327 simulado. */
class CrankCaptureTest {
    @get:Rule val tmp = TemporaryFolder()

    private val dids = listOf("2016", "2014", "2161", "2162")

    private fun did(d: String, vararg payload: Int) =
        FakeElm.can("7E8", 0x62, d.substring(0, 2).toInt(16), d.substring(2).toInt(16), *payload)

    /** ECU saudavel com motor parado: RPM 0, sincronismo 0, contador 5. */
    private fun ecu(rpm: Double = 0.0): (String) -> String? = { cmd ->
        when (cmd) {
            "010C" -> FakeElm.rpm(rpm)
            "0105" -> FakeElm.can("7E8", 0x41, 0x05, 0x82)  // 90 °C
            "010F" -> FakeElm.can("7E8", 0x41, 0x0F, 0x46)  // 30 °C
            "222016" -> did("2016", 0x00)
            "222014" -> did("2014", 0x00)
            "222161" -> did("2161", 0x01)
            "222162" -> did("2162", 0x00, 0x05)
            else -> "NO DATA"
        }
    }

    private fun capture(elm: Elm327, ds: List<String> = dids): Pair<Session, CrankCapture> {
        val s = SessionStore(tmp.root).start("partida", CrankCapture.columns(ds))
        return s to CrankCapture(elm, s, ds, pidTimeoutMs = 50, didTimeoutMs = 50)
    }

    /** Marca tentativa do ciclo [from] ate o ciclo [to] (inclusive, contando de 1). */
    private fun attemptBetween(s: Session, from: Int, to: Int): (String) -> Unit {
        var cycle = 0
        return { cycle++; if (cycle == from - 1 || cycle == to) s.toggleAttempt() }
    }

    @Test fun t01_validZeroRpmWithoutAttemptGivesNoDiagnosis() {
        val (_, elm) = connectedElm(ecu(0.0))
        val (s, cap) = capture(elm)
        val text = cap.run(untilRows(s, 5)).summary().joinToString("\n")
        assertTrue(text, text.contains("Nenhuma tentativa de partida foi marcada"))
        assertFalse(text, text.contains("CKP"))
        assertFalse(text, text.contains("igual a 0"))
        assertEquals(5, wideRows(s.dir).size)
    }

    @Test fun t02_validZeroRpmDuringConfirmedAttemptIsAnIndicationWithCaveat() {
        val (_, elm) = connectedElm(ecu(0.0))
        val (s, cap) = capture(elm)
        val text = cap.run(untilRows(s, 6), attemptBetween(s, 2, 5)).summary().joinToString("\n")
        assertTrue(text, text.contains("Tentativa T1: RPM válida igual a 0"))
        assertTrue(text, text.contains("indício"))
        assertTrue(text, text.contains("antes de trocar peças"))
        val rows = wideRows(s.dir)
        assertEquals(listOf("", "T1", "T1", "T1", "T1", ""), rows.map { it["tentativa"] })
    }

    @Test fun t03_rpmNoDataOrTimeoutIsNeverReportedAsZero() {
        var n = 0
        val (_, elm) = connectedElm { cmd -> if (cmd == "010C") (if (n++ % 2 == 0) "NO DATA" else null) else ecu()(cmd) }
        val (s, cap) = capture(elm)
        val report = cap.run(untilRows(s, 6), attemptBetween(s, 2, 5))
        val text = report.summary().joinToString("\n")
        assertTrue(text, text.contains("RPM indisponível"))
        assertTrue(text, text.contains("NO_DATA") && text.contains("TIMEOUT"))
        assertTrue(text, text.contains("NÃO é RPM zero"))
        assertFalse(text, text.contains("igual a 0"))
        // nenhuma celula de RPM com valor; motivo preservado
        val rows = wideRows(s.dir)
        assertTrue(rows.all { it["Rotação (rpm)"] == "" })
        assertEquals(setOf("NO_DATA", "TIMEOUT"), rows.map { it["rpm_status"] }.toSet())
        val samples = csv(s.dir, "amostras.csv").filter { it[4] == "rpm" }
        assertTrue(samples.any { it[6] == "NO_DATA" && it[11] == "NO DATA" })
    }

    @Test fun t04_missingMiddleDidKeepsColumnsAligned() {
        val base = ecu()
        val (_, elm) = connectedElm { cmd -> if (cmd == "222014") "NO DATA" else base(cmd) }
        val (s, cap) = capture(elm)
        cap.run(untilRows(s, 3))
        val head = csv(s.dir, "dados.csv").first()
        assertEquals(3 + 2 * CrankCapture.columns(dids).size, head.size)
        for (r in wideRows(s.dir)) {
            assertEquals("", r["Camshaft top dead center synchronization"])
            assertEquals("NO_DATA", r["did_2014_0_8_status"])
            assertEquals("1", r["Top dead center sensor signal"])          // valor do 2161 no lugar certo
            assertEquals("5", r["Crankshaft sync loss counter"])           // valor do 2162 no lugar certo
            assertEquals("0", r["Crankshaft synchronization"])
        }
    }

    @Test fun t05_partialRenaultResponseKeepsValidValuesAndFlagsMissing() {
        val base = ecu()
        // 2162 precisa de 2 bytes e chega so 1; 2161 responde negativo
        val (_, elm) = connectedElm { cmd ->
            when (cmd) {
                "222162" -> did("2162", 0x00)
                "222161" -> FakeElm.can("7E8", 0x7F, 0x22, 0x31)
                else -> base(cmd)
            }
        }
        val (s, cap) = capture(elm)
        cap.run(untilRows(s, 2))
        for (r in wideRows(s.dir)) {
            assertEquals("PARSE_ERROR", r["did_2162_0_16_status"])
            assertEquals("NEGATIVE_RESPONSE", r["did_2161_0_8_status"])
            assertEquals("OK", r["did_2016_0_8_status"])
            assertEquals("0", r["Crankshaft synchronization"])
            assertEquals("90", r["Temp. água (°C)"])
        }
        assertTrue(csv(s.dir, "amostras.csv").any { it[4] == "did_2161_0_8" && it[10] == "NRC 0x31" })
    }

    @Test fun t06_timeoutAfterSeveralReadingsPreservesDataAndLogsEvent() {
        var rpmCalls = 0
        val base = ecu(850.0)
        val (_, elm) = connectedElm { cmd ->
            if (cmd == "010C") rpmCalls++
            if (rpmCalls > 10 && !cmd.startsWith("AT")) null else base(cmd)  // ECU silencia, adaptador vivo
        }
        val (s, cap) = capture(elm)
        val report = cap.run(untilRows(s, 13))
        val rows = wideRows(s.dir)
        assertEquals(13, rows.size)
        assertTrue(rows.take(10).all { it["Rotação (rpm)"] == "850" && it["rpm_status"] == "OK" })
        assertTrue(rows.drop(10).all { it["rpm_status"] == "TIMEOUT" && it["Rotação (rpm)"] == "" })
        assertTrue(rows.drop(10).all { it["tensao_adaptador_status"] == "OK" })
        val events = csv(s.dir, "eventos.csv").map { it[2] }
        assertTrue(events.toString(), "ECU_NO_RESPONSE" in events)
        assertTrue(report.complete)
        assertEquals(Session.STATUS_COMPLETE, props(s.dir).getProperty("status"))
    }

    @Test fun t07_bluetoothDropDuringCrankPreservesFileAndMarksIncomplete() {
        lateinit var fake: FakeElm
        var rpmCalls = 0
        val base = ecu(200.0)
        val pair = connectedElm { cmd ->
            if (cmd == "010C" && ++rpmCalls == 6) fake.disconnected = true
            base(cmd)
        }
        fake = pair.first
        val (s, cap) = capture(pair.second)
        val report = cap.run({ true }, attemptBetween(s, 2, 100))
        assertFalse(report.complete)
        assertTrue(report.endReason, report.endReason.contains("Bluetooth"))
        val rows = wideRows(s.dir)
        assertEquals(6, rows.size)  // 5 ciclos completos + o ciclo interrompido
        assertTrue(rows.take(5).all { it["Rotação (rpm)"] == "200" })
        assertEquals("TRANSPORT_ERROR", rows.last()["rpm_status"])
        assertEquals("NOT_SAMPLED", rows.last()["did_2016_0_8_status"])
        val events = csv(s.dir, "eventos.csv").map { it[2] }
        assertTrue(events.toString(), "DISCONNECT" in events)
        assertEquals("SESSION_END", events.last())
        assertEquals(Session.STATUS_INCOMPLETE, props(s.dir).getProperty("status"))
        // a tentativa aberta foi fechada e o resumo usa as leituras validas dela
        assertTrue(report.summary().joinToString("\n").contains("Tentativa T1: a ECU informou rotação"))
    }

    @Test fun t13_stopInTheMiddleOfACycleWritesCompleteRowAndClosesFile() {
        val (_, elm) = connectedElm(ecu())
        val (s, cap) = capture(elm)
        // 1a chamada = while do ciclo 1; 2..4 = PIDs; 5..8 = DIDs; 9 = while do ciclo 2;
        // 10 = 010C do ciclo 2; 11 = 0105 -> falso: para no meio do ciclo 2
        val report = cap.run(StopAfter(10))
        assertTrue(report.complete)
        val rows = wideRows(s.dir)
        assertEquals(2, rows.size)
        val last = rows.last()
        assertEquals("OK", last["rpm_status"])
        assertEquals("NOT_SAMPLED", last["temp_agua_status"])
        assertEquals("NOT_SAMPLED", last["did_2162_0_16_status"])
        assertEquals(Session.STATUS_COMPLETE, props(s.dir).getProperty("status"))
        assertTrue(s.closed)
    }

    @Test fun syncCounterDecreaseIsNotReportedAsLoss() {
        var n = 0
        val base = ecu()
        val (_, elm) = connectedElm { cmd -> if (cmd == "222162") did("2162", 0x00, if (n++ == 0) 0x09 else 0x01) else base(cmd) }
        val (s, cap) = capture(elm)
        val text = cap.run(untilRows(s, 10)).summary().joinToString("\n")
        assertTrue(text, text.contains("diminuiu"))
        assertFalse(text, text.contains("mudou de"))
    }
}
