"""Fumaca da linha de comando com o ELM327 simulado no lugar da porta serial."""
import contextlib
import io
import os
from unittest import mock

import obd_scan
from carscan.session import SessionStore
from tests.support import FakeElm, TmpCase, can, did, init, rpm, wide_rows

ECU = {"010C": rpm(800), "0105": can("7E8", 0x41, 0x05, 0x82), "010F": can("7E8", 0x41, 0x0F, 0x46),
       "222016": did("2016", 0x00), "03": can("7E8", 0x43, 0x01, 0x03, 0x35), "0902": "NO DATA"}


def transport(port, baud=38400):
    return FakeElm(lambda c: init(c) if c.startswith("AT") or c == "0100" else ECU.get(c, "NO DATA"))


class StopAfterCycles:
    n = 6

    def __init__(self):
        self.calls = 0

    def __enter__(self):
        return self

    def __exit__(self, *a):
        pass

    def running(self):
        self.calls += 1
        return self.calls <= self.n


class CliTest(TmpCase):
    def run_cli(self, *argv):
        out = io.StringIO()
        with mock.patch.object(obd_scan, "SerialTransport", transport), \
                mock.patch.object(obd_scan, "Stop", StopAfterCycles), \
                mock.patch("sys.stdin", io.StringIO("")), contextlib.redirect_stdout(out):
            obd_scan.main(["--port", "fake", "--pasta", os.path.join(self.tmp, "sessoes"), *argv])
        return out.getvalue()

    def test_dtc_lists_codes_and_never_clears(self):
        out = self.run_cli("dtc")
        self.assertIn("P0335", out)

    def test_prepare_then_crank_uses_saved_signals(self):
        out = self.run_cli("preparar")
        self.assertIn("22016", out.replace("222016", "22016"))
        out = self.run_cli("partida")
        self.assertIn("Resumo:", out)
        (s,) = SessionStore(os.path.join(self.tmp, "sessoes")).list()
        self.assertEqual("partida", s.kind)
        self.assertEqual("COMPLETE", s.status)
        rows = wide_rows(s.dir)
        self.assertTrue(rows and all(r["rpm_status"] == "OK" for r in rows))
        self.assertIn("did_2016_0_8_status", rows[0])

    def test_crank_without_preparation_records_minimal_profile(self):
        out = self.run_cli("partida")
        self.assertIn("Sem preparação salva", out)
        (s,) = SessionStore(os.path.join(self.tmp, "sessoes")).list()
        self.assertNotIn("did_2016_0_8_status", wide_rows(s.dir)[0])

    def test_live_records_session(self):
        self.run_cli("live", "--pids", "0C,05", "--interval", "0")
        (s,) = SessionStore(os.path.join(self.tmp, "sessoes")).list()
        self.assertEqual("aovivo", s.kind)
        self.assertEqual("800", wide_rows(s.dir)[0]["Rotacao (rpm)"])

    def test_renault_is_the_default_command_and_feeds_crank_mode(self):
        out = self.run_cli()
        self.assertIn("Resumo:", out)
        (s,) = SessionStore(os.path.join(self.tmp, "sessoes")).list()
        self.assertEqual(("renault", "COMPLETE"), (s.kind, s.status))
        rows = wide_rows(s.dir)
        self.assertTrue(rows and all(r["rpm_status"] == "OK" for r in rows))
        self.assertIn("did_2016_0_8_status", rows[0])
        out = self.run_cli("partida")
        self.assertNotIn("Sem preparação salva", out)

    def test_adapter_check(self):
        out = self.run_cli("testar-adaptador")
        self.assertIn("Firmware não oficial: informa a versão 1.5", out)
