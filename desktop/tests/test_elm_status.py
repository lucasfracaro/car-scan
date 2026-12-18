"""BUG-05: cada tipo de falha chega como um status diferente, com o texto bruto preservado."""
import unittest

from carscan import obd
from carscan.elm import QueryStatus
from tests.support import can, connected_elm, rpm


class ElmStatusTest(unittest.TestCase):
    def test_ok(self):
        _, elm = connected_elm(lambda c: rpm(800) if c == "010C" else None)
        r = obd.query_pid(elm, 0x0C)
        self.assertEqual(QueryStatus.OK, r.status)
        self.assertEqual(800, r.reading[1])
        self.assertIn("41 0C", r.query.raw)

    def test_no_data(self):
        _, elm = connected_elm(lambda c: "NO DATA")
        r = obd.query_pid(elm, 0x0C)
        self.assertEqual(QueryStatus.NO_DATA, r.status)
        self.assertIsNone(r.reading)
        self.assertEqual("NO DATA", r.query.raw)

    def test_timeout_without_prompt(self):
        _, elm = connected_elm(lambda c: None)
        r = obd.query_pid(elm, 0x0C, timeout_ms=50)
        self.assertEqual(QueryStatus.TIMEOUT, r.status)
        self.assertIsNone(r.reading)

    def test_negative_response_keeps_nrc(self):
        _, elm = connected_elm(lambda c: can("7E8", 0x7F, 0x22, 0x31))
        r = obd.query_renault(elm, "2016")
        self.assertEqual(QueryStatus.NEGATIVE_RESPONSE, r.status)
        self.assertEqual("NRC 0x31", r.query.error)

    def test_bus_error(self):
        _, elm = connected_elm(lambda c: "CAN ERROR")
        self.assertEqual(QueryStatus.BUS_ERROR, obd.query_pid(elm, 0x0C).status)

    def test_adapter_error(self):
        _, elm = connected_elm(lambda c: "?")
        self.assertEqual(QueryStatus.ADAPTER_ERROR, obd.query_pid(elm, 0x0C).status)

    def test_port_drop_is_transport_error(self):
        fake, elm = connected_elm(lambda c: rpm(800))
        fake.disconnected = True
        self.assertEqual(QueryStatus.TRANSPORT_ERROR, obd.query_pid(elm, 0x0C).status)
        self.assertEqual(QueryStatus.TRANSPORT_ERROR, elm.adapter_voltage()[0].status)

    def test_answer_for_another_pid_is_not_accepted(self):
        _, elm = connected_elm(lambda c: can("7E8", 0x41, 0x05, 0x7B))
        r = obd.query_pid(elm, 0x0C)
        self.assertEqual(QueryStatus.UNEXPECTED_RESPONSE, r.status)
        self.assertIsNone(r.reading)

    def test_truncated_pid_is_parse_error(self):
        _, elm = connected_elm(lambda c: can("7E8", 0x41, 0x0C, 0x03))
        self.assertEqual(QueryStatus.PARSE_ERROR, obd.query_pid(elm, 0x0C).status)

    def test_adapter_voltage(self):
        _, elm = connected_elm(lambda c: None)
        q, v = elm.adapter_voltage()
        self.assertEqual(QueryStatus.OK, q.status)
        self.assertAlmostEqual(12.4, v)

    def test_protocol_letter_is_not_stripped(self):
        """O programa antigo fazia lstrip('A') e transformava 'AA' (protocolo A) em ''."""
        from tests.support import FakeElm, init
        fake = FakeElm(lambda c: "AA" if c == "ATDPN" else init(c))
        e = fake.elm()
        e.init()
        self.assertEqual("A", e.protocol)
        self.assertTrue(e.is_can)
        self.assertFalse(e.is_can11)
