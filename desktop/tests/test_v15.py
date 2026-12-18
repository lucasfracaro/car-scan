"""Regressao do QA v0.1.5 (V15-T01 a V15-T18, os que da para simular sem hardware)."""
import os
import time

from carscan import adapter_check, crank, discovery, obd, retention
from carscan.auto import ARMED, AutoRecorder, AutoSettings
from carscan.crank import CrankCapture, CrankTiming
from carscan.discovery import Capabilities, DiscoveryCache
from carscan.elm import QueryStatus
from carscan.session import Cell, Column, Outcome, SessionStore
from tests.support import (FAST, FakeElm, StepClock, TmpCase, can, caps, connected_elm, did, init, long_rows,
                           parse_csv, props, rpm, sampled, until_rows, wide_rows)


def evs(d):
    return parse_csv(os.path.join(d, "eventos.csv"))[1:]


class V15Test(TmpCase):
    def auto(self, connect, enabled, on_report, cfg=None):
        cfg = cfg or AutoSettings(idle_retry_ms=1000, ecu_poll_ms=1000, close_after_silence_ms=3000)
        return AutoRecorder(connect, SessionStore(os.path.join(self.tmp, "sessions"), StepClock(50)),
                            DiscoveryCache(os.path.join(self.tmp, "c.properties")), lambda: cfg, enabled,
                            sleep=lambda ms: None, on_report=on_report,
                            timing=lambda c: CrankTiming(pid_timeout_ms=50, did_timeout_ms=50, silent_poll_ms=1,
                                                         reconnect_delays_ms=(1,), close_after_silence_ms=c.close_after_silence_ms))

    def test_t01_mark_without_ecu_starts_recording_with_evidence(self):
        _, elm = connected_elm(lambda c: "NO DATA")
        st = {"on": True, "s": None}
        rec = self.auto(lambda: elm, lambda: st["on"], lambda s, r: st.update(on=False, s=s))
        self.assertEqual(ARMED, rec.mark()[0])
        with open(os.path.join(self.tmp, "sessions", "marcas.csv"), encoding="utf-8") as f:
            self.assertIn("MARK_WITHOUT_RECORDING", f.read())
        rec.run_loop()
        s = st["s"]
        ev = evs(s.dir)
        self.assertTrue(any(e[2] == "ATTEMPT_MARKED_EARLY" for e in ev))
        self.assertTrue(any(e[2] == "ECU_LOST_DURING_ATTEMPT" and e[3] == "T1" and e[4].startswith("confirmado") for e in ev))
        p = props(s.dir)
        self.assertEqual("partida marcada pelo usuário", p["inicio_motivo"])
        self.assertIn("perda da ECU", p["protegida"])
        with open(os.path.join(s.dir, "resumo.txt"), encoding="utf-8") as f:
            t = f.read()
        self.assertIn("RPM indisponível", t)
        self.assertIn("NÃO é RPM zero", t)
        self.assertNotIn("igual a 0", t)
        self.assertTrue(any(r["tentativa"] == "T1" and r["tensao_adaptador_status"] == "OK" for r in wide_rows(s.dir)))

    def test_t01_voltage_drop_starts_recording_and_keeps_pre_roll(self):
        n = {"i": 0}

        def resp(c):
            if c == "ATRV":
                n["i"] += 1
                return "12.4V" if n["i"] < 4 else "10.1V"
            return init(c) if c.startswith("AT") else "NO DATA"
        elm = FakeElm(resp).elm()
        elm.init()
        st = {"on": True, "s": None}
        self.auto(lambda: elm, lambda: st["on"], lambda s, r: st.update(on=False, s=s)).run_loop()
        s = st["s"]
        self.assertTrue(props(s.dir)["inicio_motivo"].startswith("queda de tensão"))
        self.assertGreaterEqual(sum(1 for r in long_rows(s.dir) if r["qualidade"] == "PRE_ROLL"), 4)
        self.assertTrue(any(e[2] == "PRE_ROLL" for e in evs(s.dir)))

    def test_t02_first_request_is_rpm_not_dtc(self):
        fake, elm = connected_elm(lambda c: rpm(0) if c == "010C" else "DELAY:200:NO DATA")
        c = caps([])
        s = SessionStore(self.tmp).start("partida", crank.columns(c))
        before = len(fake.commands)
        CrankCapture(elm, s, c, FAST, dtc_snapshots=True).run(until_rows(s, 1))
        self.assertEqual("010C", fake.commands[before])

    def test_t03_sessions_are_chained_with_explicit_gap(self):
        st = {"ecu": True, "rpm": 0, "reports": 0, "on": True}

        def resp(c):
            if c == "010C" and st["ecu"]:
                st["rpm"] += 1
                if st["rpm"] % 5 == 0:
                    st["ecu"] = False
                return rpm(800)
            if c == "0100" and st["ecu"]:
                return "7E8 06 41 00 BE 3E B8 11"
            return "NO DATA"
        _, elm = connected_elm(resp)

        def report(s, r):
            st["reports"] += 1
            if st["reports"] == 2:
                st["on"] = False
            else:
                st["ecu"] = True
        self.auto(lambda: elm, lambda: st["on"], report).run_loop()
        lst = SessionStore(os.path.join(self.tmp, "sessions")).list()
        self.assertEqual(2, len(lst))
        second = props(lst[1].dir)
        self.assertEqual(props(lst[0].dir)["cadeia"], second["cadeia"])
        self.assertEqual("2", second["segmento"])
        self.assertEqual(lst[0].id, second["sessao_anterior"])
        self.assertTrue(any(e[2] == "GAP" and "não foi registrado" in e[4] for e in evs(lst[1].dir)))

    def test_t04_probe_states_are_distinct(self):
        c = caps([])
        _, nrc = connected_elm(lambda x: can("7E8", 0x7F, 0x01, 0x12) if x == "0100" else "NO DATA")
        s = SessionStore(self.new_folder()).start("partida", crank.columns(c))
        r = CrankCapture(nrc, s, c, FAST).run(until_rows(s, 6))
        self.assertEqual([], r.silences)
        self.assertTrue(any(e[2] == "RPM_UNAVAILABLE" for e in evs(s.dir)))
        _, wrong = connected_elm(lambda x: rpm(800) if x == "0100" else "NO DATA")
        s = SessionStore(self.new_folder()).start("partida", crank.columns(c))
        r = CrankCapture(wrong, s, c, FAST).run(until_rows(s, 6))
        self.assertEqual([], r.silences)
        self.assertTrue(any(e[2] == "ECU_PROBE" and "inconclusiva" in e[4] for e in evs(s.dir)))
        _, mute = connected_elm(lambda x: None if x == "010C" else "NO DATA")
        s = SessionStore(self.new_folder()).start("partida", crank.columns(c))
        r = CrankCapture(mute, s, c, FAST).run(until_rows(s, 4))
        self.assertEqual([], r.silences)
        ev = [e[2] for e in evs(s.dir)]
        self.assertNotIn("ECU_SILENT", ev)
        self.assertIn("ADAPTER_UNRESPONSIVE", ev)

    def test_t05_preliminary_loss_not_confirmed_is_not_alerted(self):
        n = {"p": 0}

        def resp(c):
            if c == "0100":
                n["p"] += 1
                return "7E8 06 41 00 BE 3E B8 11" if n["p"] == 2 else "NO DATA"
            return "NO DATA"
        _, elm = connected_elm(resp)
        c = caps([])
        s = SessionStore(self.tmp).start("partida", crank.columns(c))
        s.toggle_attempt()
        t = "\n".join(CrankCapture(elm, s, c, FAST).run(until_rows(s, 4)).summary())
        self.assertNotIn("ATENÇÃO", t)
        ev = [e[2] for e in evs(s.dir)]
        self.assertNotIn("ECU_LOST_DURING_ATTEMPT", ev)
        self.assertIn("ECU_RESPONDING", ev)

    def test_t06_late_answer_during_ati_handshake_never_reaches_next_command(self):
        st = {"first": True}

        def resp(c):
            if c == "010C":
                if st["first"]:
                    st["first"] = False
                    return None
                return rpm(800)
            return "NO DATA"
        fake, elm = connected_elm(resp)
        base = fake.responder

        def with_late(c):
            if c == "ATI" and not st["first"]:
                fake.inject(rpm(4000) + "\r\r>")   # resposta atrasada do 010C chega antes da identificacao
                return "ELM327 v1.5"
            return base(c)
        fake.responder = with_late
        self.assertEqual(QueryStatus.TIMEOUT, obd.query_pid(elm, 0x0C, timeout_ms=50).status)
        r = obd.query_pid(elm, 0x0C, timeout_ms=500)
        self.assertEqual(800, r.reading[1])
        self.assertIn("3E 80", r.query.error)

    def test_t06_two_prompts_in_one_chunk_are_split(self):
        n = {"i": 0}

        def resp(c):
            if c != "010C":
                return "NO DATA"
            n["i"] += 1
            return "RAW:" + rpm(800) + "\r\r>" + rpm(4000) + "\r\r>" if n["i"] == 1 else rpm(900)
        _, elm = connected_elm(resp)
        self.assertEqual(800, obd.query_pid(elm, 0x0C).reading[1])
        second = obd.query_pid(elm, 0x0C, timeout_ms=500)
        self.assertEqual(900, second.reading[1])
        self.assertIn("descartado", second.query.error)

    def test_t07_iso_tp_automaton_rejects_extra_and_invalid_frames(self):
        table = {
            "010C": rpm(800) + "\r7E8 21 00 00 00 00 00 00 00",
            "0105": "7E8 03 41 05 1FF",
            "010F": can("7E8", 0x41, 0x0F, 0x46) + "\r" + can("7E8", 0x41, 0x0F, 0x47),
            "0142": "7E8 10 14 49 02 01 56 46 31\r7E8 03 41 42 00",
        }
        _, elm = connected_elm(lambda c: table.get(c, "NO DATA"))
        for pid in (0x0C, 0x05, 0x0F, 0x42):
            self.assertEqual(QueryStatus.PARSE_ERROR, obd.query_pid(elm, pid).status, f"01{pid:02X}")

    def test_t08_dtc_reads_are_validated(self):
        table = {"03": None, "07": can("7E8", 0x47, 0x02, 0x01, 0x03),
                 "0101": can("7E8", 0x41, 0x0C, 0x81, 0x07, 0x65, 0x00), "0A": can("7E8", 0x4A, 0x01, 0x03, 0x35),
                 "020200": can("7E8", 0x42, 0x02, 0x00, 0x03, 0x35)}
        _, elm = connected_elm(lambda c: table[c] if c in table else "NO DATA")
        reads = {r.mode: r for r in obd.dtc_snapshot(elm, 50)}
        self.assertEqual(QueryStatus.TIMEOUT, reads["03"].status)
        self.assertEqual(QueryStatus.PARSE_ERROR, reads["07"].status)
        self.assertNotEqual(QueryStatus.OK, reads["0101"].status)
        self.assertEqual(["P0335"], reads["0A"].codes)
        self.assertEqual(["freeze frame: P0335"], reads["0202"].codes)

    def test_t09_crank_profile_first_full_profile_only_when_stable(self):
        table = {"010C": rpm(850), "222016": did("2016", 0), "222030": did("2030", 0, 10)}
        _, elm = connected_elm(lambda c: table.get(c, "NO DATA"))
        c = Capabilities("6", {0x0C}, ["2016", "2030"], {}, None, "x")
        s = SessionStore(self.tmp, StepClock(50)).start("auto", crank.columns(c, True))
        cyc = {"n": 0}

        def cb(_):
            cyc["n"] += 1
            if cyc["n"] in (200, 240):
                s.toggle_attempt()
        CrankCapture(elm, s, c, FAST, full=True).run(until_rows(s, 260), cb)
        ev = evs(s.dir)
        self.assertTrue(any(e[2] == "PROFILE_SWITCH" and "completo" in e[4] for e in ev))
        self.assertTrue(any(e[2] == "PROFILE_SWITCH" and "partida" in e[4] for e in ev))
        rows = long_rows(s.dir)
        in_attempt = [r for r in rows if r["tentativa"] == "T1"]
        self.assertTrue(in_attempt)
        self.assertFalse(any(r["sinal"].startswith("did_2030") for r in in_attempt))
        self.assertTrue(any(r["sinal"].startswith("did_2030") for r in rows))

    def test_t09_never_read_channels_do_not_starve_fast_ones(self):
        _, elm = connected_elm(lambda c: rpm(0) if c == "010C" else "NO DATA")
        c = caps(discovery.CRANK_DIDS)
        s = SessionStore(self.tmp, StepClock(50)).start("partida", crank.columns(c))
        CrankCapture(elm, s, c, FAST).run(until_rows(s, 13))
        self.assertGreaterEqual(len(sampled(wide_rows(s.dir), "tensao_adaptador")), 2)

    def test_t10_expired_deadline_skips_header_and_marks_untested(self):
        fake, elm = connected_elm(lambda c: None if c.startswith("22") else "DELAY:30:NO DATA")
        before = len(fake.commands)
        c = discovery.run(elm, timeout_ms=50, budget_ms=1)
        self.assertTrue(c.aborted)
        self.assertTrue(all(c.failed.get(d) == "NAO_TESTADO" for d in discovery.CRANK_DIDS))
        self.assertNotIn("ATSH7E0", fake.commands[before:])

    def test_t11_cache_of_another_ecu_is_not_used(self):
        cache = DiscoveryCache(os.path.join(self.tmp, "c.properties"))
        cache.save(Capabilities("6", {0x0C}, ["2016"], {}, None, "a", ecu="7E8:4100BE3EB811"))
        self.assertIsNotNone(cache.get("6", ecu="7E8:4100BE3EB811"))
        self.assertIsNone(cache.get("6", ecu="7E8:4100FFFFFFFF"))
        self.assertFalse(cache.save(Capabilities("6", {0x0C, 0x42}, ["2005"], {}, None, "b", ecu="7E8:4100BE3EB811")))
        self.assertEqual(["2016"], cache.get("6").dids)

    def test_t12_retention_never_deletes_active_or_unexported_failure(self):
        store = SessionStore(os.path.join(self.tmp, "sessions"))
        active = store.start("auto", [Column("a", "A")])
        active.row({"a": Cell(1.0, QueryStatus.OK)})
        nok = store.start("partida", [Column("a", "A")])
        nok.toggle_attempt()
        nok.toggle_attempt()
        nok.set_outcome("T1", Outcome.NOT_STARTED)
        nok.close("ok")
        ok = store.start("partida", [Column("a", "A")])
        ok.close("ok")
        future = (time.time() + 86400) * 1000
        r = retention.prune(store.root, 0, 0, now_ms=future)
        self.assertTrue(os.path.exists(active.dir))
        self.assertTrue(os.path.exists(nok.dir))
        self.assertFalse(os.path.exists(ok.dir))
        self.assertTrue(r.over_limit)
        store.mark_exported(nok.dir)
        retention.prune(store.root, 0, 0, now_ms=future)
        self.assertFalse(os.path.exists(nok.dir), "exportada pode sair")
        active.close("ok")

    def test_t16_outcome_after_session_closed_is_persisted_and_summary_updated(self):
        _, elm = connected_elm(lambda c: rpm(0) if c == "010C" else "NO DATA")
        c = caps([])
        s = SessionStore(self.tmp).start("partida", crank.columns(c))
        cyc = {"n": 0}

        def cb(_):
            cyc["n"] += 1
            if cyc["n"] in (1, 5):
                s.toggle_attempt()
        CrankCapture(elm, s, c, FAST).run(until_rows(s, 6), cb)
        self.assertTrue(s.closed)
        s.set_outcome("T1", Outcome.NOT_STARTED)
        self.assertEqual("ATTEMPT_RESULT", evs(s.dir)[-1][2])
        p = props(s.dir)
        self.assertEqual(Outcome.NOT_STARTED, p["resultado_T1"])
        self.assertIn("protegida", p)
        with open(os.path.join(s.dir, "resumo.txt"), encoding="utf-8") as f:
            self.assertIn("marcada como NÃO PEGOU", f.read())

    def test_t18_adapter_check_requires_valid_answers(self):
        table = {"ATDPN": "ERROR", "0100": can("7E9", 0x41, 0x00, 0xBE, 0x3E, 0xB8, 0x11), "STI": "?"}
        e = FakeElm(lambda c: table.get(c) or init(c)).elm()
        e.init()
        r = adapter_check.run(e)
        self.assertFalse(r.app_compatible)
        self.assertFalse(r.needs["ATDPN (protocolo)"])
        self.assertFalse(r.needs["0100 (central responde)"])

    def test_boundary_rows_are_flagged_in_wide_table(self):
        n = {"i": 0}
        ref = {}

        def resp(c):
            if c == "010C":
                n["i"] += 1
                if n["i"] == 3:
                    ref["s"].toggle_attempt()
                return rpm(0)
            return "NO DATA"
        _, elm = connected_elm(resp)
        c = caps([])
        s = SessionStore(self.tmp).start("partida", crank.columns(c))
        ref["s"] = s
        CrankCapture(elm, s, c, FAST).run(until_rows(s, 5))
        self.assertEqual(1, sum(1 for r in wide_rows(s.dir) if r["qualidade"] == "FRONTEIRA_TENTATIVA"))
