package br.carscan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdapterCheckTest {
    private fun elm(version: String, rejects: Set<String> = emptySet(), extra: (String) -> String? = { null }): Pair<FakeElm, Elm327> {
        val fake = FakeElm { cmd ->
            extra(cmd) ?: when {
                cmd in rejects -> "?"
                cmd == "ATI" || cmd == "ATZ" -> "ELM327 v$version"
                cmd == "AT@1" -> "OBDII to RS232 Interpreter"
                cmd == "AT@2" -> "ABC123"
                cmd == "ATPPS" -> "00:FF F 01:FF F"
                cmd == "ATIGN" -> "ON"
                cmd == "ATRD" -> "00"
                cmd == "STI" -> "?"
                cmd == "0100" -> "7E8 06 41 00 BE 3E B8 11"
                else -> FakeElm.init(cmd)
            }
        }
        val e = fake.elm(); e.init()
        return fake to e
    }

    @Test fun nonexistentVersionIsCertainClone() {
        val r = AdapterCheck.run(elm("1.5").second)
        assertEquals(AdapterCheck.Verdict.CLONE_CERTAIN, r.verdict)
        assertTrue(r.appCompatible)
    }

    @Test fun rejectingCommandsOfClaimedVersionIsLikelyClone() {
        val r = AdapterCheck.run(elm("2.1", rejects = setOf("ATPPS", "ATIGN")).second)
        assertEquals(AdapterCheck.Verdict.CLONE_LIKELY, r.verdict)
        assertTrue(r.findings.toString(), r.findings.any { it.contains("ATPPS") && it.contains("ATIGN") })
    }

    @Test fun fullCommandSetShowsNoCloneSignsWithoutClaimingGenuine() {
        val r = AdapterCheck.run(elm("1.4b").second)
        assertEquals(AdapterCheck.Verdict.NO_CLONE_SIGNS, r.verdict)
        assertTrue(r.lines().joinToString("\n").contains("não prova que é original"))
    }

    @Test fun stnChipIsRecognised() {
        val r = AdapterCheck.run(elm("1.4b", extra = { if (it == "STI") "STN1110 v4.0.1" else null }).second)
        assertEquals(AdapterCheck.Verdict.STN, r.verdict)
    }

    @Test fun neverWritesToTheAdapter() {
        val (fake, e) = elm("1.5")
        AdapterCheck.run(e)
        assertFalse(fake.commands.any { it.startsWith("ATPP") && it != "ATPPS" || it.startsWith("AT@3") || it.startsWith("ATSD") })
    }

    @Test fun missingRenaultHeaderIsReportedAsIncompatible() {
        val r = AdapterCheck.run(elm("1.5", rejects = setOf("ATCRA7E8")).second)
        assertFalse(r.appCompatible)
        assertTrue(r.lines().joinToString("\n").contains("ATSH/ATCRA"))
    }

    @Test fun lowPowerAcceptedAdapterIsReinitialized() {
        val (fake, e) = elm("1.4b")
        val r = AdapterCheck.run(e, lpWaitMs = 1)
        assertEquals(AdapterCheck.LowPower.ACCEPTED, r.lowPower)
        val after = fake.commands.drop(fake.commands.indexOf("ATLP") + 1)
        assertTrue("reinicia depois do ATLP", after.contains("ATZ") && after.contains("ATH1"))
        assertTrue(r.lines().any { it.contains("ATLP") && it.contains("não grava nada") })
    }

    @Test fun lowPowerNotSupported() {
        val r = AdapterCheck.run(elm("1.5", rejects = setOf("ATLP")).second, lpWaitMs = 1)
        assertEquals(AdapterCheck.LowPower.NOT_SUPPORTED, r.lowPower)
        assertTrue(r.lines().any { it.contains("não reconhece") })
    }

    @Test fun lowPowerWithoutWakeIsReported() {
        var asleep = false
        val (fake, e) = elm("1.4b")
        val awake = fake.responder
        fake.responder = { cmd -> if (cmd == "ATLP") { asleep = true; "OK" } else if (asleep) null else awake(cmd) }
        val r = AdapterCheck.run(e, lpWaitMs = 1)
        assertEquals(AdapterCheck.LowPower.NO_WAKE, r.lowPower)
    }
}
