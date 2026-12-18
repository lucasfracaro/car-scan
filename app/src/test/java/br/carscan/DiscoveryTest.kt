package br.carscan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DiscoveryTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun did(d: String, vararg payload: Int) =
        FakeElm.can("7E8", 0x62, d.substring(0, 2).toInt(16), d.substring(2).toInt(16), *payload)

    @Test fun findsRespondingDidsAndKeepsReasonForTheOthers() {
        val (_, elm) = connectedElm { cmd ->
            when (cmd) {
                "222016" -> did("2016", 0)
                "222005" -> did("2005", 0x04, 0xB0)
                "22200E" -> FakeElm.can("7E8", 0x7F, 0x22, 0x31)
                else -> "NO DATA"
            }
        }
        val c = Discovery.run(elm, timeoutMs = 50)
        assertEquals(listOf("2016", "2005"), c.dids)
        assertEquals("NEGATIVE_RESPONSE NRC 0x31", c.failed["200E"])
        assertEquals("NO_DATA", c.failed["2014"]?.substringBefore(" "))
    }

    @Test fun t20_slowDidsDoNotBlockPreparationBeyondBudget() {
        val (_, elm) = connectedElm { cmd -> if (cmd.startsWith("22")) null else "NO DATA" }  // DIDs mudos
        val t0 = System.currentTimeMillis()
        val c = Discovery.run(elm, timeoutMs = 50, budgetMs = 150)
        val took = System.currentTimeMillis() - t0
        assertTrue("levou $took ms", took < 1000)
        assertTrue(c.dids.isEmpty())
        assertTrue(c.failed.values.any { it == "NAO_TESTADO" })
        assertTrue(c.failed.values.any { it.startsWith("TIMEOUT") })
    }

    @Test fun cacheRoundTripPerProtocol() {
        val cache = DiscoveryCache(File(tmp.root, "c.properties"))
        assertNull(cache.get("6"))
        val c = Capabilities("6", setOf(0x0C, 0x42), listOf("2016", "2005"), mapOf("2014" to "NO_DATA"), "VF1XXX", "2026-12-18")
        cache.save(c)
        cache.save(c.copy(protocol = "3", dids = emptyList()))
        assertEquals(c, DiscoveryCache(File(tmp.root, "c.properties")).get("6"))
        assertEquals(emptyList<String>(), cache.get("3")!!.dids)
    }

    @Test fun profileReadsNewSignalsWhenSupportedAndOrdersByPriority() {
        val c = Capabilities("6", setOf(0x0C, 0x42, 0x05), listOf("2016", "2005", "200E", "FD8B"), emptyMap(), null, "x")
        val keys = CrankProfile.channels(c).map { it.key }
        assertEquals(listOf("ATRV", "0142", "2016", "2005", "200E", "0105", "FD8B"), keys)
        val noBitmap = CrankProfile.channels(c.copy(pids = emptySet())).map { it.key }
        assertTrue("0142 só com suporte anunciado", "0142" !in noBitmap && "0105" in noBitmap)
    }
}
