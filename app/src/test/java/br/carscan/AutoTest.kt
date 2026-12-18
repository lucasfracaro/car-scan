package br.carscan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AutoTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun waitsForAdapterAndEcuRecordsAndClosesAfterLongSilence() {
        var ecuOn = false
        var rpmCalls = 0
        var connects = 0
        var enabled = true
        val responder: (String) -> String? = { cmd ->
            when {
                !ecuOn -> "NO DATA"
                cmd == "010C" -> { rpmCalls++; if (rpmCalls > 20) { ecuOn = false; "NO DATA" } else FakeElm.rpm(850.0) }
                cmd == "0100" -> "7E8 06 41 00 BE 3E B8 11"
                else -> "NO DATA"
            }
        }
        val store = SessionStore(File(tmp.root, "sessions"), StepClock(50))
        val sleeps = mutableListOf<Long>()
        val rec = AutoRecorder(
            connect = { connects++; if (connects < 3) null else connectedElm(responder).second },
            store = store,
            cache = DiscoveryCache(File(tmp.root, "c.properties")),
            settings = { AutoSettings(idleRetryMs = 1000, ecuPollMs = 1000, closeAfterSilenceMs = 60_000) },
            isEnabled = { enabled },
            sleep = { ms -> sleeps.add(ms); if (sleeps.size == 6) ecuOn = true },
            timing = { CrankTiming(pidTimeoutMs = 50, didTimeoutMs = 50, silentPollMs = 1000, reconnectDelaysMs = listOf(1), closeAfterSilenceMs = it.closeAfterSilenceMs) },
            onReport = { _, _ -> enabled = false },
        )
        rec.runLoop()
        val sessions = store.list()
        assertEquals(1, sessions.size)
        val s = sessions.single()
        assertEquals("auto", s.kind)
        assertEquals(Session.STATUS_COMPLETE, s.status)
        assertTrue(s.endReason!!, s.endReason!!.contains("ECU sem resposta por mais de 1 min"))
        assertTrue(wideRows(s.dir).count { it["Rotação (rpm)"] == "850" } >= 15)
        assertTrue(File(s.dir, "falhas.csv").exists())
        assertTrue(connects >= 3)
    }

    @Test fun usesFullScanWhenAvailable() {
        val cache = DiscoveryCache(File(tmp.root, "c.properties"))
        cache.save(Capabilities("6", setOf(0x0C, 0x0B), listOf("2030"), emptyMap(), null, "x"), DiscoveryCache.SLOT_FULL)
        val (_, elm) = connectedElm { cmd -> if (cmd == "010C") FakeElm.rpm(800.0) else "NO DATA" }
        val store = SessionStore(File(tmp.root, "sessions"))
        var enabled = true
        val rec = AutoRecorder({ null }, store, cache, { AutoSettings() }, { enabled })
        val t = Thread { Thread.sleep(300); enabled = false }.apply { start() }
        rec.record(elm)
        t.join()
        val s = store.list().single()
        val head = csv(s.dir, "dados.csv").first()
        assertTrue(head.toString(), head.any { it.startsWith("Pressao coletor") } && head.any { it.startsWith("Inlet camshaft dephaser set point") })
        assertEquals("completo", props(s.dir).getProperty("perfil"))
    }

    @Test fun retentionDeletesOldAndOversizedButKeepsCurrent() {
        val root = File(tmp.root, "sessions").apply { mkdirs() }
        val now = System.currentTimeMillis()
        fun mk(name: String, ageDays: Int, bytes: Int): File {
            val d = File(root, name).apply { mkdirs() }
            File(d, "dados.csv").apply { writeBytes(ByteArray(bytes)); setLastModified(now - ageDays * 86_400_000L) }
            return d
        }
        mk("a_velha", 10, 10)
        mk("b", 3, 600)
        mk("c", 2, 600)
        val current = mk("d_gravando", 1, 600)
        val r = Retention.prune(root, maxDays = 7, maxBytes = 1300, nowMs = now, keep = setOf(current))
        assertEquals(listOf("a_velha", "b"), r.deleted)
        assertTrue(File(root, "c").exists() && current.exists())
    }
}
