package br.carscan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Regressão do QA v0.1.5 (V15-T01 a V15-T18, os que dá para simular sem hardware). */
class V15Test {
    @get:Rule val tmp = TemporaryFolder()

    private fun did(d: String, vararg payload: Int) =
        FakeElm.can("7E8", 0x62, d.substring(0, 2).toInt(16), d.substring(2).toInt(16), *payload)

    private fun events(dir: File) = csv(dir, "eventos.csv").drop(1)

    private fun auto(connect: () -> Elm327?, enabled: () -> Boolean, onReport: (Session, CrankReport) -> Unit,
                     cfg: AutoSettings = AutoSettings(idleRetryMs = 1000, ecuPollMs = 1000, closeAfterSilenceMs = 3_000)) =
        AutoRecorder(connect, SessionStore(File(tmp.root, "sessions"), StepClock(50)), DiscoveryCache(File(tmp.root, "c.properties")),
            { cfg }, enabled, sleep = {}, onReport = onReport,
            timing = { CrankTiming(pidTimeoutMs = 50, didTimeoutMs = 50, silentPollMs = 1, reconnectDelaysMs = listOf(1),
                closeAfterSilenceMs = it.closeAfterSilenceMs) })

    @Test fun t01_markWithoutEcuResponseStartsRecordingWithEvidence() {
        val (_, elm) = connectedElm { "NO DATA" }  // adaptador vivo (ATRV), central muda
        var enabled = true
        var session: Session? = null
        lateinit var rec: AutoRecorder
        rec = auto({ elm }, { enabled }, { s, _ -> session = s; enabled = false })
        assertEquals(AutoRecorder.Mark.Armed, rec.mark())
        assertTrue(File(tmp.root, "sessions/marcas.csv").readText().contains("MARK_WITHOUT_RECORDING"))
        rec.runLoop()
        val s = session!!
        val ev = events(s.dir)
        assertTrue(ev.map { it[2] }.toString(), ev.any { it[2] == "ATTEMPT_MARKED_EARLY" })
        assertTrue(ev.any { it[2] == "ECU_LOST_DURING_ATTEMPT" && it[3] == "T1" && it[4].startsWith("confirmado") })
        val p = props(s.dir)
        assertEquals("partida marcada pelo usuário", p.getProperty("inicio_motivo"))
        assertTrue(p.getProperty("protegida")!!.contains("perda da ECU"))
        val text = File(s.dir, "resumo.txt").readText()
        assertTrue(text, text.contains("RPM indisponível") && text.contains("NÃO é RPM zero"))
        assertFalse(text, text.contains("igual a 0"))
        assertTrue(wideRows(s.dir).any { it["tentativa"] == "T1" && it["tensao_adaptador_status"] == "OK" })
    }

    @Test fun t01_voltageDropStartsRecordingWithoutEcuAndKeepsPreRoll() {
        var n = 0
        val fake = FakeElm { cmd ->
            when (cmd) {
                "ATRV" -> if (++n < 4) "12.4V" else "10.1V"  // motor de partida puxando a bateria
                else -> if (cmd.startsWith("AT")) FakeElm.init(cmd) else "NO DATA"
            }
        }
        val elm = fake.elm().also { it.init() }
        var enabled = true
        var session: Session? = null
        auto({ elm }, { enabled }, { s, _ -> session = s; enabled = false }).runLoop()
        val s = session!!
        assertTrue(props(s.dir).getProperty("inicio_motivo"), props(s.dir).getProperty("inicio_motivo").startsWith("queda de tensão"))
        assertTrue(longRows(s.dir).count { it["qualidade"] == "PRE_ROLL" } >= 4)
        assertTrue(events(s.dir).any { it[2] == "PRE_ROLL" })
    }

    @Test fun t02_firstRequestIsRpmNotDtc() {
        val (fake, elm) = connectedElm { cmd -> if (cmd == "010C") FakeElm.rpm(0.0) else "DELAY:200:NO DATA" }
        val c = caps(emptyList())
        val s = SessionStore(tmp.root).start("partida", CrankProfile.columns(c))
        val before = fake.commands.size
        CrankCapture(elm, s, c, FAST, dtcSnapshots = true).run(untilRows(s, 1))
        assertEquals("010C", fake.commands.drop(before).first())
    }

    @Test fun t03_sessionsAreChainedWithExplicitGap() {
        var ecuOn = true
        var rpmCalls = 0
        val (_, elm) = connectedElm { cmd ->
            when {
                cmd == "010C" && ecuOn -> { if (++rpmCalls % 5 == 0) ecuOn = false; FakeElm.rpm(800.0) }
                cmd == "0100" && ecuOn -> "7E8 06 41 00 BE 3E B8 11"
                else -> "NO DATA"
            }
        }
        var reports = 0
        var enabled = true
        val rec = auto({ elm }, { enabled }, { _, _ -> if (++reports == 2) enabled = false else ecuOn = true })
        rec.runLoop()
        val list = SessionStore(File(tmp.root, "sessions")).list()
        assertEquals(2, list.size)
        val second = props(list[1].dir)
        assertEquals(props(list[0].dir).getProperty("cadeia"), second.getProperty("cadeia"))
        assertEquals("2", second.getProperty("segmento"))
        assertEquals(list[0].id, second.getProperty("sessao_anterior"))
        assertTrue(events(list[1].dir).any { it[2] == "GAP" && it[4].contains("não foi registrado") })
    }

    @Test fun t04_probeStatesAreDistinct() {
        // NRC valido ao 0100: a central responde (sem dados) -> nao e silencio
        val nrc = connectedElm { cmd -> if (cmd == "0100") FakeElm.can("7E8", 0x7F, 0x01, 0x12) else "NO DATA" }.second
        val c = caps(emptyList())
        var s = SessionStore(tmp.newFolder()).start("partida", CrankProfile.columns(c))
        var r = CrankCapture(nrc, s, c, FAST).run(untilRows(s, 6))
        assertTrue(r.silences.isEmpty())
        assertTrue(events(s.dir).any { it[2] == "RPM_UNAVAILABLE" })
        // 0100 respondido com outro PID: nao prova nada -> nao declara silencio nem ECU viva
        val wrong = connectedElm { cmd -> if (cmd == "0100") FakeElm.rpm(800.0) else "NO DATA" }.second
        s = SessionStore(tmp.newFolder()).start("partida", CrankProfile.columns(c))
        r = CrankCapture(wrong, s, c, FAST).run(untilRows(s, 6))
        assertTrue(r.silences.isEmpty())
        assertTrue(events(s.dir).any { it[2] == "ECU_PROBE" && it[4].contains("inconclusiva") })
        // adaptador sem prompt no 010C: estado da ECU desconhecido
        val mute = connectedElm { cmd -> if (cmd == "010C") null else "NO DATA" }.second
        s = SessionStore(tmp.newFolder()).start("partida", CrankProfile.columns(c))
        r = CrankCapture(mute, s, c, FAST).run(untilRows(s, 4))
        assertTrue(r.silences.isEmpty())
        val ev = events(s.dir).map { it[2] }
        assertFalse(ev.toString(), "ECU_SILENT" in ev)
        assertTrue(ev.toString(), "ADAPTER_UNRESPONSIVE" in ev)
    }

    @Test fun t05_preliminaryLossNotConfirmedIsNotAlerted() {
        var probes = 0
        val (_, elm) = connectedElm { cmd ->
            when (cmd) {
                "010C" -> "NO DATA"
                "0100" -> if (++probes == 2) "7E8 06 41 00 BE 3E B8 11" else "NO DATA"
                else -> "NO DATA"
            }
        }
        val c = caps(emptyList())
        val s = SessionStore(tmp.root).start("partida", CrankProfile.columns(c))
        s.toggleAttempt()
        val text = CrankCapture(elm, s, c, FAST).run(untilRows(s, 4)).summary().joinToString("\n")
        assertFalse(text, text.contains("ATENÇÃO"))
        assertFalse(events(s.dir).any { it[2] == "ECU_LOST_DURING_ATTEMPT" })
        assertTrue(events(s.dir).any { it[2] == "ECU_RESPONDING" })
    }

    @Test fun t06_lateAnswerDuringAtiHandshakeNeverReachesNextCommand() {
        lateinit var fake: FakeElm
        var first = true
        val pair = connectedElm { cmd ->
            when (cmd) {
                "010C" -> if (first) { first = false; null } else FakeElm.rpm(800.0)
                else -> "NO DATA"
            }
        }
        fake = pair.first
        val elm = pair.second
        val base = fake.responder
        fake.responder = { cmd ->
            // a resposta atrasada do 010C chega junto com o ATI de ressincronizacao (antes da identificacao)
            if (cmd == "ATI" && !first) { fake.inject(FakeElm.rpm(4000.0) + "\r\r>"); "ELM327 v1.5" } else base(cmd)
        }
        assertEquals(QueryStatus.TIMEOUT, Obd.queryPid(elm, 0x0C, timeoutMs = 50).status)
        val r = Obd.queryPid(elm, 0x0C, timeoutMs = 500)
        assertEquals(800.0, r.reading!!.value)
        assertTrue(r.query.error!!, r.query.error!!.contains("3E 80"))
    }

    @Test fun t06_twoPromptsInOneChunkAreSplit() {
        var n = 0
        val (_, elm) = connectedElm { cmd ->
            if (cmd != "010C") "NO DATA"
            else if (n++ == 0) "RAW:" + FakeElm.rpm(800.0) + "\r\r>" + FakeElm.rpm(4000.0) + "\r\r>"
            else FakeElm.rpm(900.0)
        }
        assertEquals(800.0, Obd.queryPid(elm, 0x0C).reading!!.value)
        val second = Obd.queryPid(elm, 0x0C, timeoutMs = 500)
        assertEquals(900.0, second.reading!!.value)
        assertTrue(second.query.error!!.contains("descartado"))
    }

    @Test fun t07_isoTpAutomatonRejectsExtraAndInvalidFrames() {
        val (_, elm) = connectedElm { cmd ->
            when (cmd) {
                "010C" -> FakeElm.rpm(800.0) + "\r7E8 21 00 00 00 00 00 00 00"     // CF depois de SF completo
                "0105" -> "7E8 03 41 05 1FF"                                       // byte invalido
                "010F" -> FakeElm.can("7E8", 0x41, 0x0F, 0x46) + "\r" + FakeElm.can("7E8", 0x41, 0x0F, 0x47)  // duas respostas
                "0142" -> "7E8 10 14 49 02 01 56 46 31\r7E8 03 41 42 00"           // SF no meio de multi-quadro
                else -> "NO DATA"
            }
        }
        for (pid in listOf(0x0C, 0x05, 0x0F, 0x42)) assertEquals("01%02X".format(pid), QueryStatus.PARSE_ERROR, Obd.queryPid(elm, pid).status)
    }

    @Test fun t08_dtcReadsAreValidated() {
        val (_, elm) = connectedElm { cmd ->
            when (cmd) {
                "03" -> null                                              // sem prompt
                "07" -> FakeElm.can("7E8", 0x47, 0x02, 0x01, 0x03)       // diz 2 codigos, traz 1
                "0101" -> FakeElm.can("7E8", 0x41, 0x0C, 0x81, 0x07, 0x65, 0x00)  // eco errado
                "0A" -> FakeElm.can("7E8", 0x4A, 0x01, 0x03, 0x35)
                "020200" -> FakeElm.can("7E8", 0x42, 0x02, 0x00, 0x03, 0x35)
                else -> "NO DATA"
            }
        }
        val reads = Obd.dtcSnapshot(elm, 50).associateBy { it.mode }
        assertEquals(QueryStatus.TIMEOUT, reads.getValue("03").status)
        assertEquals(QueryStatus.PARSE_ERROR, reads.getValue("07").status)
        assertTrue(reads.getValue("0101").status != QueryStatus.OK)
        assertEquals(listOf("P0335"), reads.getValue("0A").codes)
        assertEquals(listOf("freeze frame: P0335"), reads.getValue("0202").codes)
    }

    @Test fun t09_crankProfileFirstFullProfileOnlyWhenStable() {
        val (_, elm) = connectedElm { cmd ->
            when (cmd) {
                "010C" -> FakeElm.rpm(850.0)
                "222016" -> did("2016", 0)
                "222030" -> did("2030", 0, 10)
                else -> "NO DATA"
            }
        }
        val c = Capabilities("6", setOf(0x0C), listOf("2016", "2030"), emptyMap(), null, "x")
        val s = SessionStore(tmp.root, StepClock(50)).start("auto", CrankProfile.columns(c, true))
        var cycle = 0
        CrankCapture(elm, s, c, FAST, full = true).run(untilRows(s, 260)) {
            cycle++
            if (cycle == 200 || cycle == 240) s.toggleAttempt()
        }
        val ev = events(s.dir)
        assertTrue(ev.any { it[2] == "PROFILE_SWITCH" && it[4].contains("completo") })
        assertTrue(ev.any { it[2] == "PROFILE_SWITCH" && it[4].contains("partida") })
        val inAttempt = longRows(s.dir).filter { it["tentativa"] == "T1" }
        assertTrue(inAttempt.isNotEmpty() && inAttempt.none { it["sinal"].orEmpty().startsWith("did_2030") })
        assertTrue(longRows(s.dir).any { it["sinal"].orEmpty().startsWith("did_2030") })
    }

    @Test fun t09_neverReadChannelsDoNotStarveFastOnes() {
        val dids = Discovery.CRANK_DIDS
        val (_, elm) = connectedElm { cmd -> if (cmd == "010C") FakeElm.rpm(0.0) else "NO DATA" }
        val c = caps(dids)
        val s = SessionStore(tmp.root, StepClock(50)).start("partida", CrankProfile.columns(c))
        CrankCapture(elm, s, c, FAST).run(untilRows(s, 13))
        assertTrue(wideRows(s.dir).sampled("tensao_adaptador").size >= 2)
    }

    @Test fun t10_expiredDeadlineSkipsHeaderAndMarksUntested() {
        val (fake, elm) = connectedElm { cmd -> if (cmd.startsWith("22")) null else "DELAY:30:NO DATA" }
        val before = fake.commands.size
        val c = Discovery.run(elm, timeoutMs = 50, budgetMs = 1)
        assertTrue(c.aborted)
        assertTrue(Discovery.CRANK_DIDS.all { c.failed[it] == "NAO_TESTADO" })
        assertFalse(fake.commands.drop(before).contains("ATSH7E0"))
    }

    @Test fun t11_cacheOfAnotherEcuIsNotUsed() {
        val cache = DiscoveryCache(File(tmp.root, "c.properties"))
        cache.save(Capabilities("6", setOf(0x0C), listOf("2016"), emptyMap(), null, "a", ecu = "7E8:4100BE3EB811"))
        assertTrue(cache.get("6", ecu = "7E8:4100BE3EB811") != null)
        assertNull(cache.get("6", ecu = "7E8:4100FFFFFFFF"))
        // outro conjunto menor da mesma central nao substitui o bom
        assertFalse(cache.save(Capabilities("6", setOf(0x0C, 0x42), listOf("2005"), emptyMap(), null, "b", ecu = "7E8:4100BE3EB811")))
        assertEquals(listOf("2016"), cache.get("6")!!.dids)
    }

    @Test fun t12_retentionNeverDeletesActiveOrUnexportedFailure() {
        val store = SessionStore(File(tmp.root, "sessions"))
        val active = store.start("auto", listOf(Column("a", "A")))
        active.row(mapOf("a" to Cell(1.0, QueryStatus.OK)))
        val nok = store.start("partida", listOf(Column("a", "A")))
        nok.toggleAttempt(); nok.toggleAttempt(); nok.setOutcome("T1", Outcome.NOT_STARTED)
        nok.close("ok")
        val ok = store.start("partida", listOf(Column("a", "A"))).also { it.close("ok") }
        val r = Retention.prune(store.root, maxDays = 0, maxBytes = 0, nowMs = System.currentTimeMillis() + 86_400_000L)
        assertTrue(active.dir.exists())
        assertTrue(nok.dir.exists())
        assertFalse(ok.dir.exists())
        assertTrue(r.overLimit)
        store.markExported(nok.dir)
        Retention.prune(store.root, 0, 0, System.currentTimeMillis() + 86_400_000L)
        assertFalse("exportada pode sair", nok.dir.exists())
    }

    @Test fun t16_outcomeAfterSessionClosedIsPersistedAndSummaryUpdated() {
        val (_, elm) = connectedElm { cmd -> if (cmd == "010C") FakeElm.rpm(0.0) else "NO DATA" }
        val c = caps(emptyList())
        val s = SessionStore(tmp.root).start("partida", CrankProfile.columns(c))
        var cycle = 0
        CrankCapture(elm, s, c, FAST).run(untilRows(s, 6)) { cycle++; if (cycle == 1 || cycle == 5) s.toggleAttempt() }
        assertTrue(s.closed)
        s.setOutcome("T1", Outcome.NOT_STARTED)
        assertEquals("ATTEMPT_RESULT", events(s.dir).last()[2])
        assertEquals(Outcome.NOT_STARTED, props(s.dir).getProperty("resultado_T1"))
        assertTrue(props(s.dir).getProperty("protegida") != null)
        assertTrue(File(s.dir, "resumo.txt").readText().contains("marcada como NÃO PEGOU"))
    }

    @Test fun t18_adapterCheckRequiresValidAnswers() {
        val fake = FakeElm { cmd ->
            when (cmd) {
                "ATDPN" -> "ERROR"
                "0100" -> FakeElm.can("7E9", 0x41, 0x00, 0xBE, 0x3E, 0xB8, 0x11)  // so outro modulo
                "STI" -> "?"
                else -> FakeElm.init(cmd)
            }
        }
        val e = fake.elm(); e.init()
        val r = AdapterCheck.run(e)
        assertFalse(r.appCompatible)
        assertEquals(false, r.needs["ATDPN (protocolo)"])
        assertEquals(false, r.needs["0100 (central responde)"])
    }

    @Test fun boundaryRowsAreFlaggedInWideTable() {
        lateinit var s: Session
        var n = 0
        val (_, elm) = connectedElm { cmd -> if (cmd == "010C") { if (++n == 3) s.toggleAttempt(); FakeElm.rpm(0.0) } else "NO DATA" }
        val c = caps(emptyList())
        s = SessionStore(tmp.root).start("partida", CrankProfile.columns(c))
        CrankCapture(elm, s, c, FAST).run(untilRows(s, 5))
        assertEquals(1, wideRows(s.dir).count { it["qualidade"] == "FRONTEIRA_TENTATIVA" })
    }
}
