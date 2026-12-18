package br.carscan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Regressao do QA do commit 64fbb1f: R03 (protecao), R02 (protocolo/identidade), R01 (marcacao) e DTC. */
class R1Test {
    @get:Rule val tmp = TemporaryFolder()

    private fun events(dir: File) = csv(dir, "eventos.csv").drop(1)

    private fun auto(connect: () -> Elm327?, enabled: () -> Boolean, onReport: (Session, CrankReport) -> Unit = { _, _ -> },
                     onCycle: (String) -> Unit = {}) =
        AutoRecorder(connect, SessionStore(File(tmp.root, "sessions"), StepClock(50)), DiscoveryCache(File(tmp.root, "c.properties")),
            { AutoSettings(idleRetryMs = 1000, ecuPollMs = 1000, closeAfterSilenceMs = 3_000) }, enabled, sleep = {},
            onReport = onReport, onCycle = onCycle,
            timing = { CrankTiming(pidTimeoutMs = 50, didTimeoutMs = 50, silentPollMs = 1, reconnectDelaysMs = listOf(1),
                closeAfterSilenceMs = it.closeAfterSilenceMs) })

    @Test fun r03_attemptWithoutOutcomeIsProtectedAndLateOutcomeInvalidatesExport() {
        val store = SessionStore(File(tmp.root, "sessions"))
        val s = store.start("auto", listOf(Column("a", "A")))
        s.toggleAttempt(); s.toggleAttempt()
        s.close("ok")
        assertEquals("tentativa T1 sem resultado informado", props(s.dir).getProperty("protegida"))
        val future = System.currentTimeMillis() + 86_400_000L
        Retention.prune(store.root, 0, 0, future)
        assertTrue("sem resultado não pode ser apagada", s.dir.exists())
        store.markExported(s.dir)
        assertTrue(s.setOutcome("T1", Outcome.STARTED))
        val p = props(s.dir)
        assertNull("pegou: proteção sai", p.getProperty("protegida"))
        assertNull("cópia exportada não tem o resultado", p.getProperty("exported"))
        assertTrue(p.getProperty("exportada_antes_do_resultado") != null)
        assertEquals(Outcome.STARTED, p.getProperty("resultado_T1"))
        assertFalse(s.setOutcome("T9", Outcome.STARTED))
    }

    @Test fun r02_protocolAndIdentityAreRereadWhenEcuWakesAfterInit() {
        var ecuOn = false
        var polls = 0
        var rpmReads = 0
        val fake = FakeElm { cmd ->
            when {
                cmd == "ATDPN" -> if (ecuOn) "A6" else "A0"
                cmd == "0100" -> if (!ecuOn) { if (++polls == 3) ecuOn = true; "SEARCHING...\rUNABLE TO CONNECT" }
                    else "SEARCHING...\r7E8 06 41 00 BE 3E B8 11"
                cmd.startsWith("AT") -> FakeElm.init(cmd)
                cmd == "010C" -> { rpmReads++; FakeElm.rpm(800.0) }
                else -> "NO DATA"
            }
        }
        val elm = fake.elm()
        elm.init()
        assertFalse(elm.protocolDetected)
        assertEquals("", elm.ecuSignature)
        var enabled = true
        var session: Session? = null
        var cycles = 0
        auto({ elm }, { enabled }, { s, _ -> session = s }, onCycle = { if (++cycles >= 5) enabled = false }).runLoop()
        val s = session!!
        val p = props(s.dir)
        assertEquals("central respondeu", p.getProperty("inicio_motivo"))
        assertEquals("6", p.getProperty("protocol"))
        assertEquals("7E8:4100BE3EB811", p.getProperty("ecu"))
        assertTrue(events(s.dir).any { it[2] == "ECU_IDENTIFIED" && it[4].contains("0 -> 6") })
        assertTrue(wideRows(s.dir).count { it["rpm_status"] == "OK" } >= 3)
    }

    @Test fun r01_secondTapBeforeRecordingEndsTheMarkAndOutcomeIsKept() {
        val (_, elm) = connectedElm { cmd -> if (cmd == "010C") FakeElm.rpm(800.0) else "NO DATA" }
        var enabled = true
        var session: Session? = null
        var cycles = 0
        val rec = auto({ elm }, { enabled }, { s, _ -> session = s }, onCycle = { if (++cycles >= 4) enabled = false })
        assertEquals(AutoRecorder.Mark.Armed, rec.mark())
        val end = rec.mark()
        assertTrue("segundo toque encerra, não arma de novo", end is AutoRecorder.Mark.Ended)
        val key = (end as AutoRecorder.Mark.Ended).key
        assertTrue(key.startsWith("marca-"))
        rec.runLoop()
        val s = session!!
        val ev = events(s.dir)
        assertTrue(ev.any { it[2] == "ATTEMPT_BEFORE_RECORDING" && it[4].contains("não é RPM zero") })
        assertFalse("nenhuma tentativa fictícia aberta", ev.any { it[2] == "ATTEMPT_STARTED" || it[2] == "ATTEMPT_MARKED_EARLY" })
        assertTrue(props(s.dir).getProperty("protegida").contains("antes da gravação"))
        assertTrue(rec.setOutcome(key, Outcome.NOT_STARTED))
        assertTrue(File(tmp.root, "sessions/marcas.csv").readText().contains("MARK_RESULT"))
        assertTrue(events(s.dir).any { it[2] == "MARK_RESULT" && it[4].contains(Outcome.NOT_STARTED) })
    }

    @Test fun r01_lateOutcomeGoesToTheRightSessionEvenWithSameAttemptId() {
        val (_, elm) = connectedElm { cmd -> if (cmd == "010C") FakeElm.rpm(800.0) else "NO DATA" }
        var enabled = true
        var cycles = 0
        val keys = mutableListOf<String>()
        lateinit var rec: AutoRecorder
        rec = auto({ elm }, { enabled }, onCycle = {
            cycles++
            if (cycles == 2) rec.mark()
            if (cycles == 4) keys.add((rec.mark() as AutoRecorder.Mark.Ended).key)
            if (cycles == 6) enabled = false
        })
        rec.record(elm)
        val a = rec.last!!
        enabled = true; cycles = 0
        rec.record(elm)
        val b = rec.last!!
        assertEquals(listOf("${a.id}/T1", "${b.id}/T1"), keys)
        assertTrue(rec.setOutcome(keys[0], Outcome.NOT_STARTED))
        assertEquals(Outcome.NOT_STARTED, props(a.dir).getProperty("resultado_T1"))
        assertNull("T1 da outra gravação não muda", props(b.dir).getProperty("resultado_T1"))
        assertFalse(rec.setOutcome("outra/T1", Outcome.STARTED))
    }

    @Test fun dtcWaitsForEngineRunningStable() {
        val (_, elm) = connectedElm { cmd -> if (cmd == "010C") FakeElm.rpm(0.0) else "NO DATA" }
        val c = caps(emptyList())
        val s = SessionStore(tmp.root, StepClock(200)).start("partida", CrankProfile.columns(c))
        CrankCapture(elm, s, c, FAST, dtcSnapshots = true).run(untilRows(s, 40))
        // so a leitura final (no fechamento, sem tentativa aberta); a do inicio esperou o motor funcionar
        val labels = csv(s.dir, "falhas.csv").drop(1).map { it[2] }.toSet()
        assertEquals(setOf("fim"), labels)
        assertTrue(events(s.dir).any { it[2] == "DTC_SNAPSHOT" })
    }

    @Test fun reconnectToAnotherEcuSuspendsPreparedDids() {
        fun responder(sig: String): (String) -> String? = { cmd ->
            when {
                cmd == "0100" -> "7E8 06 41 00 $sig"
                cmd.startsWith("AT") -> FakeElm.init(cmd)
                cmd == "010C" -> FakeElm.rpm(800.0)
                cmd == "222016" -> FakeElm.can("7E8", 0x62, 0x20, 0x16, 0)
                else -> "NO DATA"
            }
        }
        lateinit var first: FakeElm
        var rpmCalls = 0
        first = FakeElm { cmd -> if (cmd == "010C" && ++rpmCalls == 5) { first.disconnected = true; null } else responder("BE 3E B8 11")(cmd) }
        val elm = first.elm(); elm.init()
        val second = FakeElm(responder("98 18 80 01"))
        val c = Capabilities("6", setOf(0x0C), listOf("2016"), emptyMap(), null, "x", ecu = "7E8:4100BE3EB811")
        val s = SessionStore(tmp.root).start("partida", CrankProfile.columns(c))
        CrankCapture(elm, s, c, FAST, reconnect = { second.elm().also { it.init() } }).run(untilRows(s, 25))
        assertTrue(events(s.dir).map { it[2] }.toString(), events(s.dir).any { it[2] == "ECU_CHANGED" })
        val n = second.commands.size
        assertTrue(n > 0)
        assertFalse("DIDs suspensos depois da reconexão", second.commands.drop(second.commands.indexOf("ATSH7E0") + 1).any { it == "222016" })
    }
}
