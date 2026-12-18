package br.carscan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Regressao do QA v0.1.7: R04 (silencio reavaliado), R01-A (resultado antes da gravacao), R02-A (identidade na captura). */
class V17Test {
    @get:Rule val tmp = TemporaryFolder()

    private fun events(dir: File) = csv(dir, "eventos.csv").drop(1)
    private val ALIVE = "7E8 06 41 00 BE 3E B8 11"

    private fun auto(connect: () -> Elm327?, enabled: () -> Boolean, onReport: (Session, CrankReport) -> Unit = { _, _ -> },
                     onCycle: (String) -> Unit = {}, cache: DiscoveryCache = DiscoveryCache(File(tmp.root, "c.properties"))) =
        AutoRecorder(connect, SessionStore(File(tmp.root, "sessions"), StepClock(50)), cache,
            { AutoSettings(idleRetryMs = 1000, ecuPollMs = 1000, closeAfterSilenceMs = 600_000) }, enabled, sleep = {},
            onReport = onReport, onCycle = onCycle,
            timing = { CrankTiming(pidTimeoutMs = 50, didTimeoutMs = 50, silentPollMs = 1, reconnectDelaysMs = listOf(1),
                closeAfterSilenceMs = it.closeAfterSilenceMs) })

    /** RT-01: 010C continua NO DATA; o 0100 volta depois do silencio -> ECU ativa, RPM indisponivel, sem nova tentativa. */
    @Test fun rt01_silenceEndsWhen0100ReturnsEvenIf010cStaysSilent() {
        var probes = 0
        val (_, elm) = connectedElm { cmd -> if (cmd == "0100") { probes++; if (probes >= 4) ALIVE else "NO DATA" } else "NO DATA" }
        val c = caps(emptyList())
        val s = SessionStore(tmp.root, StepClock(100)).start("partida", CrankProfile.columns(c))
        var cycle = 0
        val r = CrankCapture(elm, s, c, FAST).run(untilRows(s, 120)) { cycle++; if (cycle == 1 || cycle == 2) s.toggleAttempt() }
        val ev = events(s.dir).map { it[2] }
        assertTrue(ev.toString(), "ECU_SILENT" in ev)
        assertTrue(ev.toString(), events(s.dir).any { it[2] == "ECU_RESPONDING" })
        assertTrue(events(s.dir).any { it[2] == "RPM_UNAVAILABLE" && it[4].contains("depois do silêncio") })
        assertTrue("silêncio encerrado", r.silences.isNotEmpty() && r.silences.all { it.endMs != null })
    }

    /** RT-01 durante uma tentativa ja com perda confirmada: a volta do 0100 encerra o silencio sem esperar nova tentativa. */
    @Test fun rt01_insideAttemptWithConfirmedLoss() {
        var probes = 0
        val (_, elm) = connectedElm { cmd -> if (cmd == "0100") { probes++; if (probes >= 4) ALIVE else "NO DATA" } else "NO DATA" }
        val c = caps(emptyList())
        val s = SessionStore(tmp.root, StepClock(100)).start("partida", CrankProfile.columns(c))
        s.toggleAttempt()
        val r = CrankCapture(elm, s, c, FAST).run(untilRows(s, 120))
        assertTrue(events(s.dir).any { it[2] == "ECU_LOST_DURING_ATTEMPT" && it[3] == "T1" })
        assertTrue(events(s.dir).any { it[2] == "ECU_RESPONDING" && it[3] == "T1" })
        assertTrue("histórico preservado", r.silences.any { "T1" in it.attempts && it.endMs != null })
    }

    /** Resposta invalida ou timeout no meio nao forma "seguidos": sem silencio declarado. */
    @Test fun rt01_invalidAnswersBreakTheNoAnswerCount() {
        var n = 0
        val bad = FakeElm.rpm(800.0) + "\r7E8 21 00 00 00 00 00 00 00"
        val (_, elm) = connectedElm { cmd -> if (cmd == "010C") { n++; if (n % 3 == 0) bad else "NO DATA" } else "NO DATA" }
        val c = caps(emptyList())
        val s = SessionStore(tmp.root).start("partida", CrankProfile.columns(c))
        val r = CrankCapture(elm, s, c, FAST).run(untilRows(s, 12))
        assertTrue(r.silences.isEmpty())
        assertFalse(events(s.dir).any { it[2] == "ECU_SILENT" || it[2] == "ECU_PROBE" })
    }

    /** RT-02: marca, marca e NAO PEGOU antes de o adaptador conectar: a pasta da sessao tem inicio, fim e resultado. */
    @Test fun rt02_outcomeGivenBeforeAdapterConnectsGoesIntoTheSession() {
        val (_, elm) = connectedElm { cmd -> if (cmd == "010C") FakeElm.rpm(800.0) else "NO DATA" }
        var enabled = true
        var cycles = 0
        var session: Session? = null
        var connected = false
        val rec = auto({ if (connected) elm else null.also { connected = true } }, { enabled }, { s, _ -> session = s },
            onCycle = { if (++cycles >= 4) enabled = false })
        assertEquals(AutoRecorder.Mark.Armed, rec.mark())
        val key = (rec.mark() as AutoRecorder.Mark.Ended).key
        assertTrue(rec.setOutcome(key, Outcome.NOT_STARTED))
        rec.runLoop()
        val s = session!!
        val p = props(s.dir)
        assertEquals(Outcome.NOT_STARTED, p.getProperty("marca_antes_1_resultado"))
        assertTrue(p.getProperty("marca_antes_1_inicio") != null && p.getProperty("marca_antes_1_fim") != null)
        assertEquals(key, p.getProperty("marca_antes_1_marca"))
        assertTrue(events(s.dir).any { it[2] == "MARK_RESULT" && it[4].contains(Outcome.NOT_STARTED) })
        assertFalse("sem tentativa fictícia", s.attemptWindows().isNotEmpty())
    }

    /** RT-04: informacao nova depois da exportacao (Session.note) invalida a copia exportada. */
    @Test fun rt04_noteAfterExportInvalidatesExport() {
        val store = SessionStore(File(tmp.root, "sessions"))
        val s = store.start("auto", listOf(Column("a", "A")))
        s.close("ok")
        store.markExported(s.dir)
        assertTrue(s.note("MARK_RESULT", "x", mapOf("marca_antes_1_resultado" to Outcome.NOT_STARTED)))
        val p = props(s.dir)
        assertNull(p.getProperty("exported"))
        assertTrue(p.getProperty("exportada_antes_do_resultado") != null)
        assertEquals(Outcome.NOT_STARTED, p.getProperty("marca_antes_1_resultado"))
    }

    /**
     * RT-03: gravacao aberta por marcacao com o adaptador em A0 e a central muda; a central acorda em CAN11 durante
     * a captura, a identidade e confirmada fora da tentativa e a proxima sessao usa o perfil preparado dela.
     */
    @Test fun rt03_identityConfirmedDuringCaptureSwitchesToPreparedProfile() {
        var on = false
        var rpmCalls = 0
        val fake = FakeElm { cmd ->
            when {
                cmd == "ATDPN" -> if (on) "A6" else "A0"
                cmd == "0100" -> if (on) ALIVE else "SEARCHING...\rUNABLE TO CONNECT"
                cmd.startsWith("AT") -> FakeElm.init(cmd)
                cmd == "010C" -> { if (++rpmCalls == 2) on = true; if (on) FakeElm.rpm(800.0) else "SEARCHING...\rUNABLE TO CONNECT" }
                cmd == "222016" -> FakeElm.can("7E8", 0x62, 0x20, 0x16, 0)
                else -> "NO DATA"
            }
        }
        val elm = fake.elm(); elm.init()
        val cache = DiscoveryCache(File(tmp.root, "c.properties"))
        cache.save(Capabilities("6", setOf(0x0C), listOf("2016"), emptyMap(), null, "prep", ecu = "7E8:4100BE3EB811"))
        var enabled = true
        val sessions = mutableListOf<Session>()
        var cycles = 0
        lateinit var rec: AutoRecorder
        rec = auto({ elm }, { enabled }, { s, _ -> sessions.add(s); cycles = 0 }, onCycle = {
            cycles++
            if (sessions.isEmpty() && cycles == 6) rec.mark()   // solta a chave: fim da T1
            if (sessions.size == 1 && cycles >= 8) enabled = false
            if (cycles > 200) enabled = false
        }, cache = cache)
        assertEquals(AutoRecorder.Mark.Armed, rec.mark())
        rec.runLoop()
        assertEquals(2, sessions.size)
        val first = sessions[0]
        val ev = events(first.dir)
        assertTrue(ev.map { it[2] }.toString(), ev.any { it[2] == "PROTOCOL_DETECTED" })
        assertTrue(ev.any { it[2] == "ECU_IDENTIFIED" && it[4].contains("perfil preparado") })
        assertEquals("T1 mantida na primeira sessão", 1, first.attemptWindows().size)
        assertTrue(props(first.dir).getProperty("end_reason").contains("central identificada"))
        val second = props(sessions[1].dir)
        assertEquals("partida", second.getProperty("perfil"))
        assertEquals("confirmada", second.getProperty("identificacao_ecu"))
        assertTrue(wideRows(sessions[1].dir).any { r -> r.keys.any { it.startsWith("did_2016") } })
    }

    /** Perfil provisorio (central nao identificada no inicio): DIDs so depois da confirmacao. */
    @Test fun provisionalDidsWaitForIdentityConfirmation() {
        var init = true  // central muda no init: identidade desconhecida no inicio da gravacao
        val fake = FakeElm { cmd ->
            when {
                cmd == "0100" -> if (init) "NO DATA" else ALIVE
                cmd.startsWith("AT") -> FakeElm.init(cmd)
                cmd == "010C" -> FakeElm.rpm(800.0)
                cmd == "222016" -> FakeElm.can("7E8", 0x62, 0x20, 0x16, 0)
                else -> "NO DATA"
            }
        }
        val elm = fake.elm(); elm.init(); init = false
        assertEquals("", elm.ecuSignature)
        val c = Capabilities("6", setOf(0x0C), listOf("2016"), emptyMap(), null, "prep", ecu = "7E8:4100BE3EB811")
        val s = SessionStore(tmp.root, StepClock(100)).start("auto", CrankProfile.columns(c))
        var firstDidAt = -1
        var confirmedAt = -1
        val before = fake.commands.size
        CrankCapture(elm, s, c, FAST, betterProfile = { false }).run(untilRows(s, 30))
        val cmds = fake.commands.drop(before)
        firstDidAt = cmds.indexOf("222016")
        confirmedAt = cmds.indexOf("0100")
        assertTrue(cmds.toString(), confirmedAt >= 0 && firstDidAt > confirmedAt)
        assertTrue(events(s.dir).any { it[2] == "ECU_CONFIRMED" && it[4].contains("liberados") })
    }
}
