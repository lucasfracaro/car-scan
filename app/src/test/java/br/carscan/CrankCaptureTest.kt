package br.carscan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Testes T01–T09, T13, T15, T16 e T20 do relatório, com um ELM327 simulado. */
class CrankCaptureTest {
    @get:Rule val tmp = TemporaryFolder()

    private val dids = listOf("2016", "2014", "2161", "2162")

    private fun did(d: String, vararg payload: Int) =
        FakeElm.can("7E8", 0x62, d.substring(0, 2).toInt(16), d.substring(2).toInt(16), *payload)

    /** ECU saudavel: RPM [rpm], sincronismo 0, contador 5. */
    private fun ecu(rpm: Double = 0.0): (String) -> String? = { cmd ->
        when (cmd) {
            "010C" -> FakeElm.rpm(rpm)
            "0105" -> FakeElm.can("7E8", 0x41, 0x05, 0x82)  // 90 °C
            "010F" -> FakeElm.can("7E8", 0x41, 0x0F, 0x46)  // 30 °C
            "0142" -> FakeElm.can("7E8", 0x41, 0x42, 0x2E, 0xE0)  // 12.0 V
            "222016" -> did("2016", 0x00)
            "222014" -> did("2014", 0x00)
            "222161" -> did("2161", 0x01)
            "222162" -> did("2162", 0x00, 0x05)
            else -> "NO DATA"
        }
    }

    private fun capture(
        elm: Elm327, ds: List<String> = dids, clock: Clock = Clock.SYSTEM,
        reconnect: (() -> Elm327?)? = null, pids: Set<Int> = setOf(0x0C, 0x05, 0x0F),
    ): Pair<Session, CrankCapture> {
        val c = caps(ds, pids)
        val s = SessionStore(tmp.root, clock).start("partida", CrankProfile.columns(c))
        return s to CrankCapture(elm, s, c, FAST, reconnect)
    }

    /** Marca tentativa do ciclo [from] ate o ciclo [to] (inclusive, contando de 1). */
    private fun attemptBetween(s: Session, from: Int, to: Int, outcome: String? = null): (String) -> Unit {
        var cycle = 0
        return {
            cycle++
            if (cycle == from - 1) s.toggleAttempt()
            if (cycle == to) { s.toggleAttempt(); outcome?.let { o -> s.setOutcome(s.lastAttempt!!.id, o) } }
        }
    }

    private fun events(s: Session) = csv(s.dir, "eventos.csv").drop(1)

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
        assertTrue(text, text.contains("RPM válida igual a 0"))
        assertTrue(text, text.contains("indício"))
        assertTrue(text, text.contains("antes de trocar peças"))
        assertEquals(listOf("", "T1", "T1", "T1", "T1", ""), wideRows(s.dir).map { it["tentativa"] })
    }

    @Test fun t03_rpmNoDataOrTimeoutIsNeverReportedAsZero() {
        var n = 0
        val base = ecu()
        val (_, elm) = connectedElm { cmd -> if (cmd == "010C") (if (n++ % 2 == 0) "NO DATA" else null) else base(cmd) }
        val (s, cap) = capture(elm)
        val text = cap.run(untilRows(s, 6), attemptBetween(s, 2, 5)).summary().joinToString("\n")
        assertTrue(text, text.contains("RPM indisponível"))
        assertTrue(text, text.contains("NO_DATA") && text.contains("TIMEOUT"))
        assertTrue(text, text.contains("NÃO é RPM zero"))
        assertFalse(text, text.contains("igual a 0"))
        val rows = wideRows(s.dir)
        assertTrue(rows.all { it["Rotação (rpm)"] == "" })
        assertEquals(setOf("NO_DATA", "TIMEOUT"), rows.map { it["rpm_status"] }.toSet())
        val samples = longRows(s.dir).filter { it["sinal"] == "rpm" }
        assertTrue(samples.any { it["status"] == "NO_DATA" && it["resposta_bruta"] == "NO DATA" })
    }

    @Test fun t04_missingMiddleDidKeepsColumnsAligned() {
        val base = ecu()
        val (_, elm) = connectedElm { cmd -> if (cmd == "222014") "NO DATA" else base(cmd) }
        val (s, cap) = capture(elm)
        cap.run(untilRows(s, 10))
        val head = csv(s.dir, "dados.csv").first()
        assertEquals(4 + 2 * CrankProfile.columns(caps(dids)).size, head.size)
        val rows = wideRows(s.dir)  // falha se alguma linha tiver outro numero de colunas
        val r2014 = rows.sampled("did_2014_0_8").single()
        assertEquals("", r2014["Camshaft top dead center synchronization"])
        assertEquals("NO_DATA", r2014["did_2014_0_8_status"])
        assertEquals("NOT_SAMPLED", r2014["did_2161_0_8_status"])
        assertEquals("1", rows.sampled("did_2161_0_8").single()["Top dead center sensor signal"])
        assertEquals("5", rows.sampled("did_2162_0_16").single()["Crankshaft sync loss counter"])
        assertEquals("0", rows.sampled("did_2016_0_8").single()["Crankshaft synchronization"])
    }

    @Test fun t05_partialRenaultResponseKeepsValidValuesAndFlagsMissing() {
        val base = ecu()
        val (_, elm) = connectedElm { cmd ->
            when (cmd) {
                "222162" -> did("2162", 0x00)                           // precisa de 2 bytes, chega 1
                "222161" -> FakeElm.can("7E8", 0x7F, 0x22, 0x31)        // resposta negativa
                else -> base(cmd)
            }
        }
        val (s, cap) = capture(elm)
        cap.run(untilRows(s, 10))
        val rows = wideRows(s.dir)
        assertEquals("PARSE_ERROR", rows.sampled("did_2162_0_16").single()["did_2162_0_16_status"])
        assertEquals("NEGATIVE_RESPONSE", rows.sampled("did_2161_0_8").single()["did_2161_0_8_status"])
        assertEquals("0", rows.sampled("did_2016_0_8").single()["Crankshaft synchronization"])
        assertEquals("90", rows.sampled("temp_agua").single()["Temp. água (°C)"])
        assertTrue(longRows(s.dir).any { it["sinal"] == "did_2161_0_8" && it["erro"] == "NRC 0x31" })
    }

    @Test fun t06_timeoutAfterSeveralReadingsPreservesDataAndLogsEvent() {
        var rpmCalls = 0
        val base = ecu(850.0)
        val (_, elm) = connectedElm { cmd ->
            if (cmd == "010C") rpmCalls++
            if (rpmCalls > 10) "NO DATA" else base(cmd)  // ECU silencia; o adaptador (ATRV) continua vivo
        }
        val (s, cap) = capture(elm)
        val report = cap.run(untilRows(s, 14))
        val rows = wideRows(s.dir)
        assertEquals(14, rows.size)
        assertTrue(rows.take(10).all { it["Rotação (rpm)"] == "850" && it["rpm_status"] == "OK" })
        assertTrue(rows.drop(10).all { it["rpm_status"] == "NO_DATA" && it["Rotação (rpm)"] == "" })
        assertTrue(rows.drop(13).all { it["tensao_adaptador_status"] == "OK" })
        assertTrue(events(s).map { it[2] }.toString(), events(s).any { it[2] == "ECU_SILENT" })
        assertTrue(report.complete)
        assertEquals(Session.STATUS_COMPLETE, props(s.dir).getProperty("status"))
    }

    @Test fun t07_bluetoothDropWithoutReconnectPreservesFileAndMarksIncomplete() {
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
        assertEquals(6, rows.size)
        assertTrue(rows.take(5).all { it["Rotação (rpm)"] == "200" })
        assertEquals("TRANSPORT_ERROR", rows.last()["rpm_status"])
        val ev = events(s).map { it[2] }
        assertTrue(ev.toString(), "DISCONNECT" in ev)
        assertEquals("SESSION_END", ev.last())
        assertEquals(Session.STATUS_INCOMPLETE, props(s.dir).getProperty("status"))
        assertTrue(report.summary().joinToString("\n").contains("A ECU informou rotação"))
    }

    @Test fun t07_bluetoothDropReconnectsWithLimitedPolicyAndKeepsSameSession() {
        lateinit var fake: FakeElm
        var rpmCalls = 0
        val base = ecu(200.0)
        val pair = connectedElm { cmd ->
            if (cmd == "010C" && ++rpmCalls == 4) fake.disconnected = true
            base(cmd)
        }
        fake = pair.first
        var reconnectCalls = 0
        val (s, cap) = capture(pair.second, reconnect = {
            reconnectCalls++
            if (reconnectCalls < 2) null else connectedElm(ecu(300.0)).second  // 1a falha, 2a volta
        })
        val report = cap.run(untilRows(s, 10))
        assertTrue(report.complete)
        assertEquals(1, report.reconnects)
        assertEquals(2, reconnectCalls)
        val ev = events(s).map { it[2] }
        assertTrue(ev.toString(), ev.containsAll(listOf("DISCONNECT", "RECONNECT_ATTEMPT", "RECONNECTED")))
        assertEquals("300", wideRows(s.dir).last()["Rotação (rpm)"])
        assertEquals(Session.STATUS_COMPLETE, props(s.dir).getProperty("status"))
    }

    @Test fun t07_reconnectGivesUpAfterLimit() {
        lateinit var fake: FakeElm
        val pair = connectedElm { cmd -> if (cmd == "010C") fake.disconnected = true; ecu()(cmd) }
        fake = pair.first
        var calls = 0
        val (s, cap) = capture(pair.second, reconnect = { calls++; null })
        val report = cap.run({ true })
        assertFalse(report.complete)
        assertEquals(FAST.reconnectDelaysMs.size, calls)
        assertEquals(Session.STATUS_INCOMPLETE, props(s.dir).getProperty("status"))
    }

    @Test fun t08_ecuSilentWithKeyOffAndBackIsANormalKeyCycle() {
        var rpmCalls = 0
        val base = ecu(0.0)
        val (_, elm) = connectedElm { cmd ->
            if (cmd == "010C") rpmCalls++
            if (rpmCalls in 6..15) "NO DATA" else base(cmd)  // chave desligada entre a 6a e a 15a consulta
        }
        val (s, cap) = capture(elm)
        val report = cap.run(untilRows(s, 25))
        val ev = events(s).map { it[2] }
        assertTrue(ev.toString(), "ECU_SILENT" in ev && "ECU_RESPONDING" in ev)
        assertFalse(ev.toString(), "ECU_LOST_DURING_ATTEMPT" in ev)
        val text = report.summary().joinToString("\n")
        assertTrue(text, text.contains("não lê o estado da chave") && text.contains("com a chave desligada isso é esperado"))
        assertFalse(text, text.contains("ATENÇÃO"))
        // durante o silencio so o 010C e o ATRV sao lidos
        val silentRows = wideRows(s.dir).filter { it["rpm_status"] == "NO_DATA" }
        assertTrue(silentRows.drop(3).all { it["did_2016_0_8_status"] == "NOT_SAMPLED" })
    }

    @Test fun t09_ecuSilentDuringAttemptWithAdapterAliveRaisesAlertAndProbes() {
        var rpmCalls = 0
        val base = ecu(0.0)
        val (fake, elm) = connectedElm { cmd ->
            if (cmd == "010C") rpmCalls++
            if (rpmCalls >= 5 && !cmd.startsWith("AT")) "NO DATA" else base(cmd)
        }
        val (s, cap) = capture(elm)
        val sentBefore = fake.commands.size
        val report = cap.run(untilRows(s, 12), attemptBetween(s, 3, 100))
        val ev = events(s)
        assertTrue(ev.map { it[2] }.toString(), ev.any { it[2] == "ECU_LOST_DURING_ATTEMPT" && it[3] == "T1" })
        val probe = ev.single { it[2] == "ECU_PROBE" }
        assertTrue(probe[4], probe[4].startsWith("0100 NO_DATA") && probe[4].contains("cabeçalho reenviado OK"))
        val cmds = fake.commands.drop(sentBefore)
        assertTrue(cmds.contains("0100") && cmds.contains("ATSH7E0"))
        val text = report.summary().joinToString("\n")
        assertTrue(text, text.contains("ATENÇÃO: a ECU parou de responder (010C e 0100, confirmado) durante esta tentativa"))
        assertTrue(text, text.contains("Não conclui defeito da ECU"))
    }

    @Test fun t13_stopInTheMiddleOfACycleWritesCompleteRowAndClosesFile() {
        val (_, elm) = connectedElm(ecu())
        val (s, cap) = capture(elm)
        // chamada 0 = while; chamada 1 = depois do 010C -> falso: para antes do sinal secundario
        val report = cap.run(StopAfter(1))
        assertTrue(report.complete)
        val row = wideRows(s.dir).single()
        assertEquals("OK", row["rpm_status"])
        assertEquals("NOT_SAMPLED", row["tensao_adaptador_status"])
        assertEquals("NOT_SAMPLED", row["did_2162_0_16_status"])
        assertEquals(Session.STATUS_COMPLETE, props(s.dir).getProperty("status"))
        assertTrue(s.closed)
    }

    @Test fun t15_goodStartWithTransientRpmIsRecordedWithMeasuredRate() {
        val seq = listOf(0, 0, 0, 150, 250, 600, 850, 850, 850, 850).map { it.toDouble() }
        var i = 0
        val base = ecu()
        val (_, elm) = connectedElm { cmd -> if (cmd == "010C") FakeElm.rpm(seq[minOf(i++, seq.size - 1)]) else base(cmd) }
        val (s, cap) = capture(elm, clock = StepClock(5))
        val report = cap.run(untilRows(s, 10), attemptBetween(s, 2, 8, Outcome.STARTED))
        val rpm = longRows(s.dir).filter { it["sinal"] == "rpm" }.map { it["valor"] }
        assertEquals(seq.map { Obd.fmt(it) }, rpm)
        val text = report.summary().joinToString("\n")
        assertTrue(text, text.contains("marcada como PEGOU"))
        assertTrue(text, text.contains("Rotação registrada (máximo 850 rpm"))
        assertTrue(text, text.contains("por segundo"))
        assertFalse(text, text.contains("Resolução baixa"))
    }

    @Test fun t15_withoutOutcomeNothingIsPresumed() {
        val (_, elm) = connectedElm(ecu(850.0))
        val (s, cap) = capture(elm)
        val text = cap.run(untilRows(s, 5), attemptBetween(s, 2, 4)).summary().joinToString("\n")
        assertTrue(text, text.contains("resultado não marcado"))
        assertFalse(text, text.contains("partida boa para comparar"))
    }

    @Test fun t15_lowRateIsFlagged() {
        val (_, elm) = connectedElm(ecu(850.0))
        val (s, cap) = capture(elm, clock = StepClock(400))  // cada leitura "custa" 400 ms
        val text = cap.run(untilRows(s, 6), attemptBetween(s, 2, 5)).summary().joinToString("\n")
        assertTrue(text, text.contains("Resolução baixa"))
    }

    @Test fun t16_syncCounterChangeIsLoggedWithRawSequence() {
        val counter = listOf(5, 5, 7)
        var n = 0
        val base = ecu()
        val (_, elm) = connectedElm { cmd -> if (cmd == "222162") did("2162", 0x00, counter[minOf(n++, 2)]) else base(cmd) }
        val (s, cap) = capture(elm, clock = StepClock(50))
        val report = cap.run({ n < 3 })
        val ev = events(s).filter { it[2] == "SYNC_COUNTER_CHANGE" }
        assertEquals(listOf("5 -> 7"), ev.map { it[4] })
        assertEquals(listOf(5.0, 7.0), report.lossCounter.map { it.value })  // primeiro valor e cada mudança
        assertTrue(report.summary().joinToString("\n").contains("mudou de 5 para 7"))
    }

    @Test fun t16_syncCounterDecreaseIsTreatedAsResetNotLoss() {
        var n = 0
        val base = ecu()
        val (_, elm) = connectedElm { cmd -> if (cmd == "222162") did("2162", 0x00, if (n++ == 0) 0x09 else 0x01) else base(cmd) }
        val (s, cap) = capture(elm, clock = StepClock(50))
        val text = cap.run({ n < 3 }).summary().joinToString("\n")
        assertTrue(text, text.contains("diminuiu"))
        assertFalse(text, text.contains("mudou de"))
        assertTrue(events(s).any { it[2] == "SYNC_COUNTER_CHANGE" && it[4].contains("possível reinício") })
    }

    @Test fun t20_failingDidIsBackedOffSoRpmKeepsItsRate() {
        val base = ecu(850.0)
        val (_, elm) = connectedElm { cmd -> if (cmd == "222014") "NO DATA" else base(cmd) }
        val (s, cap) = capture(elm, clock = StepClock(10))
        val report = cap.run(untilRows(s, 400))
        assertEquals(400, report.rpmTotal)  // 010C em todo ciclo
        val ok = report.channelReads.getValue("2016")
        val bad = report.channelReads.getValue("2014")  // mesmo periodo, mas sem resposta
        assertTrue("2016=$ok 2014=$bad", bad * 3 < ok)
    }

    @Test fun ecuVoltage0142IsReadWhenSupported() {
        val (_, elm) = connectedElm(ecu(0.0))
        val (s, cap) = capture(elm, pids = setOf(0x0C, 0x42, 0x05, 0x0F))
        val report = cap.run(untilRows(s, 6))
        assertEquals("12", wideRows(s.dir).sampled("tensao_ecu").first()["Tensão ECU 0142 (V)"])
        assertTrue(report.summary().joinToString("\n").contains("Tensão mínima informada pela ECU (0142) em toda a gravação: 12 V"))
    }
}
