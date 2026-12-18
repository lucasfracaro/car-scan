"""Matriz do relatorio de QA v0.1.4 (os casos que da para simular sem hardware)."""
import os
import time
from dataclasses import replace

from carscan import crank, discovery, obd
from carscan.crank import CrankCapture
from carscan.discovery import Capabilities, DiscoveryCache
from carscan.elm import QueryStatus
from carscan.session import STATUS_COMPLETE, SYSTEM_CLOCK, SessionStore
from tests.support import (FAST, FakeElm, StepClock, TmpCase, can, caps, connected_elm, did, events, init, long_rows,
                           parse_csv, props, rpm, until_rows)

ANS_0100 = "7E8 06 41 00 BE 3E B8 11"


class QaTest(TmpCase):
    def capture(self, elm, dids=(), clock=SYSTEM_CLOCK, timing=FAST, reconnect=None, sleep=None):
        c = caps(dids)
        s = SessionStore(self.tmp, clock).start("partida", crank.columns(c))
        return s, CrankCapture(elm, s, c, timing, reconnect, sleep)

    def test_q01_rpm_no_data_but_ecu_answers_0100_is_not_silence(self):
        _, elm = connected_elm(lambda c: ANS_0100 if c == "0100" else "NO DATA")
        s, cap = self.capture(elm)
        r = cap.run(until_rows(s, 8))
        ev = [e[2] for e in events(s)]
        self.assertNotIn("ECU_SILENT", ev)
        self.assertIn("RPM_UNAVAILABLE", ev)
        self.assertEqual([], r.silences)

    def test_q02_negative_response_proves_ecu_is_alive(self):
        _, elm = connected_elm(lambda c: can("7E8", 0x7F, 0x01, 0x12) if c == "010C" else "NO DATA")
        s, cap = self.capture(elm)
        r = cap.run(until_rows(s, 6))
        self.assertEqual([], r.silences)
        self.assertTrue(any(x["sinal"] == "rpm" and x["status"] == "NEGATIVE_RESPONSE" and x["erro"] == "NRC 0x12"
                            for x in long_rows(s.dir)))

    def test_q04_late_response_is_discarded_not_given_to_next_command(self):
        n = {"i": 0}

        def resp(c):
            if c != "010C":
                return None
            n["i"] += 1
            return "DELAY:150:" + rpm(4000) if n["i"] == 1 else rpm(800)
        _, elm = connected_elm(resp)
        first = obd.query_pid(elm, 0x0C, timeout_ms=50)
        self.assertEqual(QueryStatus.TIMEOUT, first.status)
        time.sleep(0.2)
        second = obd.query_pid(elm, 0x0C, timeout_ms=500)
        self.assertEqual(QueryStatus.OK, second.status)
        self.assertEqual(800, second.reading[1])
        self.assertIn("descartado", second.query.error)
        self.assertIn("3E 80", second.query.error)

    def test_q06_truncated_single_frame_is_not_decoded(self):
        _, elm = connected_elm(lambda c: "7E8 07 41 0C 03 70")
        r = obd.query_pid(elm, 0x0C)
        self.assertEqual(QueryStatus.PARSE_ERROR, r.status)
        self.assertIsNone(r.reading)
        self.assertIn("truncado", r.query.error)

    def test_q07_iso_tp_sequence_is_validated(self):
        table = {
            "0902": "7E8 10 14 49 02 01 56 46 31\r7E8 21 41 41 41 41 41 41 41\r7E8 22 41 41 41 41 41 41 41",
            "0904": "7E8 10 14 49 04 01 41 41 41\r7E8 22 41 41 41 41 41 41 41\r7E8 21 41 41 41 41 41 41 41",
            "0906": "7E8 10 14 49 06 01 41 41 41\r7E8 21 41 41 41 41 41 41 41",
        }
        _, elm = connected_elm(lambda c: table.get(c, "NO DATA"))
        self.assertEqual("VF1AAAAAAAAAAAAAA", obd.read_vin(elm))
        q = elm.request("0904")
        self.assertEqual(QueryStatus.PARSE_ERROR, q.status)
        self.assertIn("fora de ordem", q.error)
        q = elm.request("0906")
        self.assertEqual(QueryStatus.PARSE_ERROR, q.status)
        self.assertIn("truncada", q.error)

    def test_q08_two_ecus_answering_are_not_mixed(self):
        _, elm = connected_elm(lambda c: can("7E9", 0x41, 0x0C, 0, 0) + "\r" + rpm(800) if c == "010C" else "NO DATA")
        self.assertEqual(800, obd.query_pid(elm, 0x0C, expected_rx="7E8").reading[1])
        _, only = connected_elm(lambda c: can("7E9", 0x41, 0x0C, 0, 0))
        self.assertEqual(QueryStatus.NO_DATA, obd.query_pid(only, 0x0C, expected_rx="7E8").status)

    def test_q09_short_did_answer_is_not_support_in_discovery(self):
        table = {"222162": did("2162", 0x00), "222016": did("2016", 0x01)}
        _, elm = connected_elm(lambda c: table.get(c, "NO DATA"))
        c = discovery.run(elm, timeout_ms=50)
        self.assertEqual(["2016"], c.dids)
        self.assertTrue(c.failed["2162"].startswith("PARSE_ERROR"))

    def test_q10_voltage_without_prompt_is_not_used(self):
        _, elm = connected_elm(lambda c: None)
        e = FakeElm(lambda c: "RAW:8.70V" if c == "ATRV" else init(c)).elm()
        q, v = e.adapter_voltage(timeout_ms=50)
        self.assertEqual(QueryStatus.TIMEOUT, q.status)
        self.assertIsNone(v)
        self.assertIn("8.7", q.error)
        self.assertIsNotNone(elm.adapter_voltage()[1])

    def test_q11_request_crossing_the_mark_is_flagged_and_excluded(self):
        n = {"i": 0}
        ref = {}

        def resp(c):
            if c == "010C":
                n["i"] += 1
                if n["i"] in (3, 6):
                    ref["s"].toggle_attempt()
                return rpm(0)
            return "NO DATA"
        _, elm = connected_elm(resp)
        s, cap = self.capture(elm)
        ref["s"] = s
        r = cap.run(until_rows(s, 8))
        self.assertEqual(2, sum(1 for p in r.rpm if p.boundary))
        self.assertGreaterEqual(sum(1 for x in long_rows(s.dir) if x["qualidade"] == "FRONTEIRA_TENTATIVA"), 2)
        self.assertIn("cruzaram o início/fim", "\n".join(r.summary()))

    def test_q12_zero_only_at_start_then_missing_is_insufficient(self):
        n = {"i": 0}

        def resp(c):
            if c == "010C":
                n["i"] += 1
                return rpm(0) if n["i"] <= 2 else "NO DATA"
            return ANS_0100 if c == "0100" else "NO DATA"
        _, elm = connected_elm(resp)
        s, cap = self.capture(elm, clock=StepClock(100))
        s.toggle_attempt()
        t = "\n".join(cap.run(until_rows(s, 12)).summary())
        self.assertIn("Evidência insuficiente", t)
        self.assertNotIn("RPM válida igual a 0 durante", t)

    def test_q13_two_attempts_have_independent_voltage(self):
        v = {"x": 12.4}
        fake = FakeElm(lambda c: f"{v['x']:.1f}V" if c == "ATRV" else (init(c) if c.startswith("AT") else rpm(200)))
        elm = fake.elm()
        elm.init()
        s, cap = self.capture(elm, clock=StepClock(60))
        cyc = {"n": 0}

        def cb(_):
            cyc["n"] += 1
            n = cyc["n"]
            if n == 1:
                v["x"] = 8.9
                s.toggle_attempt()
            elif n == 5:
                s.toggle_attempt()
            elif n == 6:
                v["x"] = 11.5
                s.toggle_attempt()
            elif n == 10:
                s.toggle_attempt()
        t = "\n".join(cap.run(until_rows(s, 12), cb).summary())
        t1 = t.split("Tentativa T1")[1].split("Tentativa T2")[0]
        t2 = t.split("Tentativa T2")[1]
        self.assertIn("8.90 V", t1)
        self.assertIn("abaixo de 9.60 V", t1)
        self.assertIn("11.50 V", t2)
        self.assertNotIn("abaixo", t2)

    def test_q15_worse_discovery_does_not_replace_good_cache_and_catalog_change_invalidates(self):
        cache = DiscoveryCache(os.path.join(self.tmp, "c.properties"))
        good = Capabilities("6", {0x0C, 0x42}, ["2016", "2005"], {}, None, "a")
        self.assertTrue(cache.save(good))
        self.assertFalse(cache.save(replace(good, dids=[], saved_at="b", aborted=True)))
        self.assertEqual(good, cache.get("6"))
        cache.save(replace(good, catalog="outro"), force=True)
        self.assertIsNone(cache.get("6"))

    def test_q16_dead_socket_without_error_becomes_transport_error(self):
        fake, elm = connected_elm(lambda c: rpm(800))
        fake.mute = True
        statuses = [obd.query_pid(elm, 0x0C, timeout_ms=30).status for _ in range(6)]
        self.assertIn(QueryStatus.TRANSPORT_ERROR, statuses)

    def test_q18_stop_during_reconnect_backoff_cancels_reconnect(self):
        ref = {}

        def resp(c):
            if c == "010C":
                ref["fake"].disconnected = True
            return rpm(0)
        ref["fake"], elm = connected_elm(resp)
        state = {"running": True, "rc": 0}

        def stop_sleep(ms):
            state["running"] = False

        def rc():
            state["rc"] += 1
        s, cap = self.capture(elm, timing=replace(FAST, reconnect_delays_ms=(5000, 5000)), reconnect=rc, sleep=stop_sleep)
        r = cap.run(lambda: state["running"])
        self.assertEqual(0, state["rc"])
        self.assertEqual(STATUS_COMPLETE, props(s.dir)["status"])
        self.assertEqual("parado pelo usuário", r.end_reason)

    def test_q22_dtc_snapshot_is_saved_per_module_without_clearing(self):
        table = {"03": can("7E8", 0x43, 0x01, 0x03, 0x35), "07": can("7E8", 0x47, 0x00),
                 "0101": can("7E8", 0x41, 0x01, 0x81, 0x07, 0x65, 0x00), "010C": rpm(800)}  # falhas so com motor estavel
        fake, elm = connected_elm(lambda c: table.get(c, "NO DATA"))
        c = caps([])
        s = SessionStore(self.tmp, StepClock(200)).start("partida", crank.columns(c))
        CrankCapture(elm, s, c, FAST, dtc_snapshots=True).run(until_rows(s, 60))
        rows = parse_csv(os.path.join(s.dir, "falhas.csv"))[1:]
        self.assertTrue(any(r[2] == "inicio" and r[3] == "03" and r[4] == "7E8" and r[6] == "P0335" for r in rows), rows)
        self.assertTrue(any(r[2] == "inicio" and r[3] == "0A" and r[5] == "NO_DATA" for r in rows))
        self.assertTrue(any(r[3] == "0101" and "MIL acesa" in r[6] for r in rows))
        self.assertTrue(any(r[2] == "fim" for r in rows))
        self.assertNotIn("04", fake.commands, "nunca envia modo 04")
        with open(os.path.join(s.dir, "resumo.txt"), encoding="utf-8") as f:
            self.assertIn("Resumo:", f.read())

    def test_q23_protocol_and_init_are_validated(self):
        fake = FakeElm(lambda c: {"ATDPN": "AA", "ATAT1": "?"}.get(c) or init(c))
        e = fake.elm()
        e.init()
        self.assertEqual("A", e.protocol)
        self.assertFalse(e.is_can11)
        self.assertTrue(any(i.startswith("ATAT1") for i in e.init_issues), e.init_issues)
        c = discovery.run(e, timeout_ms=30)
        self.assertEqual([], c.dids)
        self.assertIn("não é CAN 11 bits", c.failed["DIDs"])

    def test_q24_ecu_voltage_tested_directly_when_not_in_bitmap(self):
        _, elm = connected_elm(lambda c: can("7E8", 0x41, 0x42, 0x2E, 0xE0) if c == "0142" else "NO DATA")
        self.assertIn(0x42, discovery.run(elm, timeout_ms=50).pids)

    def test_full_profile_reads_every_supported_pid_and_did(self):
        c = Capabilities("6", {0x0C, 0x05, 0x0B, 0x11, 0x0F}, ["2016", "2030"], {}, None, "x")
        keys = [ch.key for ch in crank.channels(c, full=True)]
        for k in ("010B", "0111", "2030"):
            self.assertIn(k, keys)
        self.assertNotIn("010C", keys)
        self.assertTrue(any(col.id == "pid_010B" for col in crank.columns(c, full=True)))
