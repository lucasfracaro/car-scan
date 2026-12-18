package br.carscan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BUG-05: cada tipo de falha chega como um status diferente, com o texto bruto preservado. */
class ElmStatusTest {

    @Test fun okResponse() {
        val (_, elm) = connectedElm { if (it == "010C") FakeElm.rpm(800.0) else null }
        val r = Obd.queryPid(elm, 0x0C)
        assertEquals(QueryStatus.OK, r.status)
        assertEquals(800.0, r.reading!!.value)
        assertTrue(r.query.raw.contains("41 0C"))
    }

    @Test fun noData() {
        val (_, elm) = connectedElm { "NO DATA" }
        val r = Obd.queryPid(elm, 0x0C)
        assertEquals(QueryStatus.NO_DATA, r.status)
        assertNull(r.reading)
        assertEquals("NO DATA", r.query.raw)
    }

    @Test fun timeoutWithoutPrompt() {
        val (_, elm) = connectedElm { null }
        val r = Obd.queryPid(elm, 0x0C, timeoutMs = 50)
        assertEquals(QueryStatus.TIMEOUT, r.status)
        assertNull(r.reading)
    }

    @Test fun negativeResponseKeepsNrc() {
        val (_, elm) = connectedElm { FakeElm.can("7E8", 0x7F, 0x22, 0x31) }
        val r = Obd.queryRenault(elm, "2016")
        assertEquals(QueryStatus.NEGATIVE_RESPONSE, r.status)
        assertEquals("NRC 0x31", r.query.error)
    }

    @Test fun busError() {
        val (_, elm) = connectedElm { "CAN ERROR" }
        assertEquals(QueryStatus.BUS_ERROR, Obd.queryPid(elm, 0x0C).status)
    }

    @Test fun adapterError() {
        val (_, elm) = connectedElm { "?" }
        assertEquals(QueryStatus.ADAPTER_ERROR, Obd.queryPid(elm, 0x0C).status)
    }

    @Test fun bluetoothDropIsTransportError() {
        val (fake, elm) = connectedElm { FakeElm.rpm(800.0) }
        fake.disconnected = true
        val r = Obd.queryPid(elm, 0x0C)
        assertEquals(QueryStatus.TRANSPORT_ERROR, r.status)
        assertEquals(QueryStatus.TRANSPORT_ERROR, elm.adapterVoltage().first.status)
    }

    @Test fun answerForAnotherPidIsNotAccepted() {
        // resposta atrasada de 0105 chegando quando se pediu 010C
        val (_, elm) = connectedElm { FakeElm.can("7E8", 0x41, 0x05, 0x7B) }
        val r = Obd.queryPid(elm, 0x0C)
        assertEquals(QueryStatus.UNEXPECTED_RESPONSE, r.status)
        assertNull(r.reading)
    }

    @Test fun truncatedPidIsParseError() {
        val (_, elm) = connectedElm { FakeElm.can("7E8", 0x41, 0x0C, 0x03) }
        assertEquals(QueryStatus.PARSE_ERROR, Obd.queryPid(elm, 0x0C).status)
    }

    @Test fun adapterVoltage() {
        val (_, elm) = connectedElm { null }
        val (q, v) = elm.adapterVoltage()
        assertEquals(QueryStatus.OK, q.status)
        assertEquals(12.4, v!!, 1e-9)
    }
}
