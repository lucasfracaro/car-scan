"""Regressao do QA do commit 64fbb1f: R03 (protecao), R02 (protocolo/identidade), R01 (marcacao) e DTC."""
import os
import time

from carscan import crank, retention
from carscan.auto import ARMED, ENDED, AutoRecorder, AutoSettings
from carscan.crank import CrankCapture, CrankTiming
from carscan.discovery import Capabilities, DiscoveryCache
from carscan.session import Column, Outcome, SessionStore
from tests.support import FAST, FakeElm, StepClock, TmpCase, can, caps, connected_elm, init, parse_csv, props, rpm, until_rows, wide_rows


def evs(d):
    return parse_csv(os.path.join(d, "eventos.csv"))[1:]


class R1Test(TmpCase):
    def auto(self, connect, enabled, on_report=lambda s, r: None, on_cycle=lambda s: None):
        cfg = AutoSettings(idle_retry_ms=1000, ecu_poll_ms=1000, close_after_silence_ms=3000)
        return AutoRecorder(connect, SessionStore(os.path.join(self.tmp, "sessions"), StepClock(50)),
                            DiscoveryCache(os.path.join(self.tmp, "c.properties")), lambda: cfg, enabled,
                            sleep=lambda ms: None, on_report=on_report, on_cycle=on_cycle,
                            timing=lambda c: CrankTiming(pid_timeout_ms=50, did_timeout_ms=50, silent_poll_ms=1,
                                                         reconnect_delays_ms=(1,), close_after_silence_ms=c.close_after_silence_ms))

    def test_r03_attempt_without_outcome_is_protected_and_late_outcome_invalidates_export(self):
        store = SessionStore(os.path.join(self.tmp, "sessions"))
        s = store.start("auto", [Column("a", "A")])
        s.toggle_attempt()
        s.toggle_attempt()
        s.close("ok")
        self.assertEqual("tentativa T1 sem resultado informado", props(s.dir)["protegida"])
        future = (time.time() + 86400) * 1000
        retention.prune(store.root, 0, 0, now_ms=future)
        self.assertTrue(os.path.exists(s.dir), "sem resultado não pode ser apagada")
        store.mark_exported(s.dir)
        self.assertTrue(s.set_outcome("T1", Outcome.STARTED))
        p = props(s.dir)
        self.assertNotIn("protegida", p)
        self.assertNotIn("exported", p, "cópia exportada não tem o resultado")
        self.assertIn("exportada_antes_do_resultado", p)
        self.assertEqual(Outcome.STARTED, p["resultado_T1"])
        self.assertFalse(s.set_outcome("T9", Outcome.STARTED))

    def test_r02_protocol_and_identity_are_reread_when_ecu_wakes_after_init(self):
        st = {"on": False, "polls": 0}

        def resp(c):
            if c == "ATDPN":
                return "A6" if st["on"] else "A0"
            if c == "0100":
                if not st["on"]:
                    st["polls"] += 1
                    if st["polls"] == 3:
                        st["on"] = True
                    return "SEARCHING...\rUNABLE TO CONNECT"
                return "SEARCHING...\r7E8 06 41 00 BE 3E B8 11"
            if c.startswith("AT"):
                return init(c)
            return rpm(800) if c == "010C" else "NO DATA"
        elm = FakeElm(resp).elm()
        elm.init()
        self.assertFalse(elm.protocol_detected)
        self.assertEqual("", elm.ecu_signature)
        run = {"on": True, "n": 0, "s": None}

        def cyc(_):
            run["n"] += 1
            if run["n"] >= 5:
                run["on"] = False
        self.auto(lambda: elm, lambda: run["on"], lambda s, r: run.update(s=s), cyc).run_loop()
        s = run["s"]
        p = props(s.dir)
        self.assertEqual("central respondeu", p["inicio_motivo"])
        self.assertEqual("6", p["protocol"])
        self.assertEqual("7E8:4100BE3EB811", p["ecu"])
        self.assertTrue(any(e[2] == "ECU_IDENTIFIED" and "0 -> 6" in e[4] for e in evs(s.dir)))
        self.assertGreaterEqual(sum(1 for r in wide_rows(s.dir) if r["rpm_status"] == "OK"), 3)

    def test_r01_second_tap_before_recording_ends_the_mark_and_outcome_is_kept(self):
        _, elm = connected_elm(lambda c: rpm(800) if c == "010C" else "NO DATA")
        run = {"on": True, "n": 0, "s": None}

        def cyc(_):
            run["n"] += 1
            if run["n"] >= 4:
                run["on"] = False
        rec = self.auto(lambda: elm, lambda: run["on"], lambda s, r: run.update(s=s), cyc)
        self.assertEqual(ARMED, rec.mark()[0])
        kind, _, key = rec.mark()
        self.assertEqual(ENDED, kind, "segundo toque encerra, não arma de novo")
        self.assertTrue(key.startswith("marca-"))
        rec.run_loop()
        s = run["s"]
        ev = evs(s.dir)
        self.assertTrue(any(e[2] == "ATTEMPT_BEFORE_RECORDING" and "não é RPM zero" in e[4] for e in ev))
        self.assertFalse(any(e[2] in ("ATTEMPT_STARTED", "ATTEMPT_MARKED_EARLY") for e in ev), "nenhuma tentativa fictícia")
        self.assertIn("antes da gravação", props(s.dir)["protegida"])
        self.assertTrue(rec.set_outcome(key, Outcome.NOT_STARTED))
        with open(os.path.join(self.tmp, "sessions", "marcas.csv"), encoding="utf-8") as f:
            self.assertIn("MARK_RESULT", f.read())
        self.assertTrue(any(e[2] == "MARK_RESULT" and Outcome.NOT_STARTED in e[4] for e in evs(s.dir)))

    def test_r01_late_outcome_goes_to_the_right_session_even_with_same_attempt_id(self):
        _, elm = connected_elm(lambda c: rpm(800) if c == "010C" else "NO DATA")
        run = {"on": True, "n": 0}
        keys = []
        ref = {}

        def cyc(_):
            run["n"] += 1
            if run["n"] == 2:
                ref["rec"].mark()
            if run["n"] == 4:
                keys.append(ref["rec"].mark()[2])
            if run["n"] == 6:
                run["on"] = False
        rec = self.auto(lambda: elm, lambda: run["on"], on_cycle=cyc)
        ref["rec"] = rec
        rec.record(elm)
        a = rec.last
        run.update(on=True, n=0)
        rec.record(elm)
        b = rec.last
        self.assertEqual([f"{a.id}/T1", f"{b.id}/T1"], keys)
        self.assertTrue(rec.set_outcome(keys[0], Outcome.NOT_STARTED))
        self.assertEqual(Outcome.NOT_STARTED, props(a.dir)["resultado_T1"])
        self.assertNotIn("resultado_T1", props(b.dir), "T1 da outra gravação não muda")
        self.assertFalse(rec.set_outcome("outra/T1", Outcome.STARTED))

    def test_dtc_waits_for_engine_running_stable(self):
        _, elm = connected_elm(lambda c: rpm(0) if c == "010C" else "NO DATA")
        c = caps([])
        s = SessionStore(self.tmp, StepClock(200)).start("partida", crank.columns(c))
        CrankCapture(elm, s, c, FAST, dtc_snapshots=True).run(until_rows(s, 40))
        labels = {r[2] for r in parse_csv(os.path.join(s.dir, "falhas.csv"))[1:]}
        self.assertEqual({"fim"}, labels, "chave ligada e motor parado: só a leitura do fechamento")

    def test_reconnect_to_another_ecu_suspends_prepared_dids(self):
        def responder(sig):
            def r(c):
                if c == "0100":
                    return "7E8 06 41 00 " + sig
                if c.startswith("AT"):
                    return init(c)
                if c == "010C":
                    return rpm(800)
                if c == "222016":
                    return can("7E8", 0x62, 0x20, 0x16, 0)
                return "NO DATA"
            return r
        n = {"rpm": 0}
        first_r = responder("BE 3E B8 11")
        holder = {}

        def first_resp(c):
            if c == "010C":
                n["rpm"] += 1
                if n["rpm"] == 5:
                    holder["f"].disconnected = True
                    return None
            return first_r(c)
        first = FakeElm(first_resp)
        holder["f"] = first
        elm = first.elm()
        elm.init()
        second = FakeElm(responder("98 18 80 01"))

        def reconnect():
            e = second.elm()
            e.init()
            return e
        c = Capabilities("6", {0x0C}, ["2016"], {}, None, "x", ecu="7E8:4100BE3EB811")
        s = SessionStore(self.tmp).start("partida", crank.columns(c))
        CrankCapture(elm, s, c, FAST, reconnect=reconnect).run(until_rows(s, 25))
        self.assertTrue(any(e[2] == "ECU_CHANGED" for e in evs(s.dir)), [e[2] for e in evs(s.dir)])
        after = second.commands[second.commands.index("ATSH7E0") + 1:] if "ATSH7E0" in second.commands else second.commands
        self.assertNotIn("222016", after, "DIDs suspensos depois da reconexão")
