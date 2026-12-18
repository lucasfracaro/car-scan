package br.carscan

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Locale

class SessionTest {
    @get:Rule val tmp = TemporaryFolder()
    private val savedLocale = Locale.getDefault()

    @After fun restoreLocale() = Locale.setDefault(savedLocale)

    private val cols = listOf(Column("a", "Sinal A", "V"), Column("b", "Throttle position, reference", "%"),
        Column("c", "Texto \"com aspas\"", ""))

    @Test fun t14_appKilledDuringCaptureIsRecoveredAsIncomplete() {
        val store = SessionStore(tmp.root)
        val s = store.start("partida", cols)
        repeat(10) { s.row(mapOf("a" to Cell(12.0 + it / 10.0, QueryStatus.OK))) }
        s.toggleAttempt()
        s.row(mapOf("a" to Cell(9.5, QueryStatus.OK)))
        // app morto aqui: nada de close(). Um novo processo abre o mesmo diretorio:
        val again = SessionStore(tmp.root)
        val rec = again.recoverIncomplete()
        assertEquals(1, rec.size)
        assertEquals(Session.STATUS_INCOMPLETE, rec[0].status)
        assertEquals(Session.STATUS_INCOMPLETE, props(s.dir).getProperty("status"))
        val rows = wideRows(s.dir)
        assertEquals(11, rows.size)
        assertEquals("9.5", rows.last()["Sinal A (V)"])
        assertEquals("T1", rows.last()["tentativa"])
        assertEquals("SESSION_RECOVERED", csv(s.dir, "eventos.csv").last()[2])
        assertTrue(again.recoverIncomplete().isEmpty())  // nao recupera duas vezes
        assertEquals(listOf(s.dir), again.unexportedIncomplete().map { it.dir })
        again.markExported(s.dir)
        assertTrue(again.unexportedIncomplete().isEmpty())
    }

    @Test fun sessionsAreNeverOverwritten() {
        val store = SessionStore(tmp.root)
        val a = store.start("partida", cols); a.close("ok")
        val b = store.start("partida", cols); b.close("ok")
        assertFalse(a.dir == b.dir)
        assertEquals(2, store.list().size)
    }

    @Test fun t19_csvIsTheSameInPtBrAndEnUs() {
        val outputs = listOf(Locale("pt", "BR"), Locale.US).map { loc ->
            Locale.setDefault(loc)
            val s = SessionStore(tmp.newFolder()).start("aovivo", cols)
            s.row(mapOf("a" to Cell(12.345, QueryStatus.OK), "b" to Cell(3.5, QueryStatus.OK),
                "c" to Cell("x,y \"z\"", QueryStatus.OK)))
            s.close("ok")
            wideRows(s.dir).map { it - "hora" - "ms" }
        }
        assertEquals(outputs[0], outputs[1])
        val r = outputs[0].single()
        assertEquals("12.345", r["Sinal A (V)"])  // 3 casas: preserva 0,001 V
        assertEquals("3.5", r["Throttle position, reference (%)"])
        assertEquals("x,y \"z\"", r["Texto \"com aspas\""])
        assertEquals("OK", r["c_status"])
    }

    @Test fun missingCellIsNotSampledNotZero() {
        val s = SessionStore(tmp.root).start("aovivo", cols)
        s.row(mapOf("b" to Cell(null, QueryStatus.NO_DATA)))
        s.close("ok")
        val r = wideRows(s.dir).single()
        assertEquals("", r["Sinal A (V)"])
        assertEquals("NOT_SAMPLED", r["a_status"])
        assertEquals("NO_DATA", r["b_status"])
    }

    @Test fun t13_jobGateOnlyAllowsNewJobAfterPreviousFinished() {
        val g = JobGate()
        assertTrue(g.tryStart())
        assertFalse(g.tryStart())
        g.stop()
        assertEquals(JobGate.State.STOPPING, g.state)
        assertFalse(g.isRunning)
        assertFalse("não pode iniciar enquanto a anterior fecha arquivos", g.tryStart())
        g.finish()
        assertTrue(g.tryStart())
    }
}
