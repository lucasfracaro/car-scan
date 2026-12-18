"""Regressao do QA v0.1.7: R04 (silencio reavaliado), R01-A (resultado antes da gravacao), R02-A (identidade)."""
import os

from carscan import crank
from carscan.auto import ARMED, ENDED, AutoRecorder, AutoSettings
from carscan.crank import CrankCapture, CrankTiming
from carscan.discovery import Capabilities, DiscoveryCache
from carscan.session import Column, Outcome, SessionStore
from tests.support import FAST, FakeElm, StepClock, TmpCase, can, caps, connected_elm, init, parse_csv, props, rpm, until_rows, wide_rows

ALIVE = "7E8 06 41 00 BE 3E B8 11"


def evs(d):
    return parse_csv(os.path.join(d, "eventos.csv"))[1:]


class V17Test(TmpCase):
    def auto(self, connect, enabled, on_report=lambda s, r: None, on_cycle=lambda s: None, cache=None):
        cfg = AutoSettings(idle_retry_ms=1000, ecu_poll_ms=1000, close_after_silence_ms=600_000)
        return AutoRecorder(connect, SessionStore(os.path.join(self.tmp, "sessions"), StepClock(50)),
                            cache or DiscoveryCache(os.path.join(self.tmp, "c.properties")), lambda: cfg, enabled,
                            sleep=lambda ms: None, on_report=on_report, on_cycle=on_cycle,
                            timing=lambda c: CrankTiming(pid_timeout_ms=50, did_timeout_ms=50, silent_poll_ms=1,
                                                         reconnect_delays_ms=(1,), close_after_silence_ms=c.close_after_silence_ms))

    def _probe_returns(self, after):
        n = {"p": 0}

        def resp(c):
            if c == "0100":
                n["p"] += 1
                return ALIVE if n["p"] >= after else "NO DATA"
            return "NO DATA"
        return resp

    def test_rt01_silence_ends_when_0100_returns_even_if_010c_stays_silent(self):
        _, elm = connected_elm(self._probe_returns(4))
        c = caps([])
        s = SessionStore(self.tmp, StepClock(100)).start("partida", crank.columns(c))
        r = CrankCapture(elm, s, c, FAST).run(until_rows(s, 120))
        ev = evs(s.dir)
        self.assertIn("ECU_SILENT", [e[2] for e in ev])
        self.assertTrue(any(e[2] == "ECU_RESPONDING" for e in ev))
        self.assertTrue(any(e[2] == "RPM_UNAVAILABLE" and "depois do silêncio" in e[4] for e in ev))
        self.assertTrue(r.silences and all(x.end_ms is not None for x in r.silences))

    def test_rt01_inside_attempt_with_confirmed_loss(self):
        _, elm = connected_elm(self._probe_returns(4))
        c = caps([])
        s = SessionStore(self.tmp, StepClock(100)).start("partida", crank.columns(c))
        s.toggle_attempt()
        r = CrankCapture(elm, s, c, FAST).run(until_rows(s, 120))
        ev = evs(s.dir)
        self.assertTrue(any(e[2] == "ECU_LOST_DURING_ATTEMPT" and e[3] == "T1" for e in ev))
        self.assertTrue(any(e[2] == "ECU_RESPONDING" and e[3] == "T1" for e in ev))
        self.assertTrue(any("T1" in x.attempts and x.end_ms is not None for x in r.silences))

    def test_rt01_invalid_answers_break_the_no_answer_count(self):
        n = {"i": 0}
        bad = rpm(800) + "\r7E8 21 00 00 00 00 00 00 00"

        def resp(c):
            if c == "010C":
                n["i"] += 1
                return bad if n["i"] % 3 == 0 else "NO DATA"
            return "NO DATA"
        _, elm = connected_elm(resp)
        c = caps([])
        s = SessionStore(self.tmp).start("partida", crank.columns(c))
        r = CrankCapture(elm, s, c, FAST).run(until_rows(s, 12))
        self.assertEqual([], r.silences)
        self.assertFalse(any(e[2] in ("ECU_SILENT", "ECU_PROBE") for e in evs(s.dir)))

    def test_rt02_outcome_given_before_adapter_connects_goes_into_the_session(self):
        _, elm = connected_elm(lambda c: rpm(800) if c == "010C" else "NO DATA")
        st = {"on": True, "n": 0, "s": None, "connected": False}

        def connect():
            if st["connected"]:
                return elm
            st["connected"] = True
            return None

        def cyc(_):
            st["n"] += 1
            if st["n"] >= 4:
                st["on"] = False
        rec = self.auto(connect, lambda: st["on"], lambda s, r: st.update(s=s), cyc)
        self.assertEqual(ARMED, rec.mark()[0])
        kind, _, key = rec.mark()
        self.assertEqual(ENDED, kind)
        self.assertTrue(rec.set_outcome(key, Outcome.NOT_STARTED))
        rec.run_loop()
        s = st["s"]
        p = props(s.dir)
        self.assertEqual(Outcome.NOT_STARTED, p["marca_antes_1_resultado"])
        self.assertIn("marca_antes_1_inicio", p)
        self.assertIn("marca_antes_1_fim", p)
        self.assertEqual(key, p["marca_antes_1_marca"])
        self.assertTrue(any(e[2] == "MARK_RESULT" and Outcome.NOT_STARTED in e[4] for e in evs(s.dir)))
        self.assertEqual([], s.attempt_windows(), "sem tentativa fictícia")

    def test_rt04_note_after_export_invalidates_export(self):
        store = SessionStore(os.path.join(self.tmp, "sessions"))
        s = store.start("auto", [Column("a", "A")])
        s.close("ok")
        store.mark_exported(s.dir)
        self.assertTrue(s.note("MARK_RESULT", "x", {"marca_antes_1_resultado": Outcome.NOT_STARTED}))
        p = props(s.dir)
        self.assertNotIn("exported", p)
        self.assertIn("exportada_antes_do_resultado", p)
        self.assertEqual(Outcome.NOT_STARTED, p["marca_antes_1_resultado"])

    def test_rt03_identity_confirmed_during_capture_switches_to_prepared_profile(self):
        st = {"on": False, "rpm": 0}

        def resp(c):
            if c == "ATDPN":
                return "A6" if st["on"] else "A0"
            if c == "0100":
                return ALIVE if st["on"] else "SEARCHING...\rUNABLE TO CONNECT"
            if c.startswith("AT"):
                return init(c)
            if c == "010C":
                st["rpm"] += 1
                if st["rpm"] == 2:
                    st["on"] = True
                return rpm(800) if st["on"] else "SEARCHING...\rUNABLE TO CONNECT"
            if c == "222016":
                return can("7E8", 0x62, 0x20, 0x16, 0)
            return "NO DATA"
        elm = FakeElm(resp).elm()
        elm.init()
        cache = DiscoveryCache(os.path.join(self.tmp, "c.properties"))
        cache.save(Capabilities("6", {0x0C}, ["2016"], {}, None, "prep", ecu="7E8:4100BE3EB811"))
        run = {"on": True, "n": 0}
        sessions = []
        ref = {}

        def report(s, r):
            sessions.append(s)
            run["n"] = 0

        def cyc(_):
            run["n"] += 1
            if not sessions and run["n"] == 6:
                ref["rec"].mark()   # solta a chave: fim da T1
            if len(sessions) == 1 and run["n"] >= 8:
                run["on"] = False
            if run["n"] > 200:
                run["on"] = False
        rec = self.auto(lambda: elm, lambda: run["on"], report, cyc, cache)
        ref["rec"] = rec
        self.assertEqual(ARMED, rec.mark()[0])
        rec.run_loop()
        self.assertEqual(2, len(sessions))
        ev = evs(sessions[0].dir)
        self.assertTrue(any(e[2] == "PROTOCOL_DETECTED" for e in ev), [e[2] for e in ev])
        self.assertTrue(any(e[2] == "ECU_IDENTIFIED" and "perfil preparado" in e[4] for e in ev))
        self.assertEqual(1, len(sessions[0].attempt_windows()))
        self.assertIn("central identificada", props(sessions[0].dir)["end_reason"])
        second = props(sessions[1].dir)
        self.assertEqual("partida", second["perfil"])
        self.assertEqual("confirmada", second["identificacao_ecu"])
        self.assertTrue(any(k.startswith("did_2016") for r in wide_rows(sessions[1].dir) for k in r))

    def test_provisional_dids_wait_for_identity_confirmation(self):
        st = {"init": True}

        def resp(c):
            if c == "0100":
                return "NO DATA" if st["init"] else ALIVE
            if c.startswith("AT"):
                return init(c)
            if c == "010C":
                return rpm(800)
            if c == "222016":
                return can("7E8", 0x62, 0x20, 0x16, 0)
            return "NO DATA"
        fake = FakeElm(resp)
        elm = fake.elm()
        elm.init()
        st["init"] = False
        self.assertEqual("", elm.ecu_signature)
        c = Capabilities("6", {0x0C}, ["2016"], {}, None, "prep", ecu="7E8:4100BE3EB811")
        s = SessionStore(self.tmp, StepClock(100)).start("auto", crank.columns(c))
        before = len(fake.commands)
        CrankCapture(elm, s, c, FAST, better_profile=lambda e: False).run(until_rows(s, 30))
        cmds = fake.commands[before:]
        self.assertIn("0100", cmds)
        self.assertIn("222016", cmds)
        self.assertGreater(cmds.index("222016"), cmds.index("0100"))
        self.assertTrue(any(e[2] == "ECU_CONFIRMED" and "liberados" in e[4] for e in evs(s.dir)))
