import os
import threading
import time

from carscan import retention
from carscan.auto import AutoRecorder, AutoSettings
from carscan.crank import CrankTiming
from carscan.discovery import SLOT_FULL, Capabilities, DiscoveryCache
from carscan.session import STATUS_COMPLETE, SessionStore
from tests.support import StepClock, TmpCase, connected_elm, parse_csv, props, rpm, wide_rows


class AutoTest(TmpCase):
    def test_waits_for_adapter_and_ecu_records_and_closes_after_long_silence(self):
        st = {"ecu": False, "rpm": 0, "connects": 0, "enabled": True}
        sleeps = []

        def responder(c):
            if not st["ecu"]:
                return "NO DATA"
            if c == "010C":
                st["rpm"] += 1
                if st["rpm"] > 20:
                    st["ecu"] = False
                    return "NO DATA"
                return rpm(850)
            return "7E8 06 41 00 BE 3E B8 11" if c == "0100" else "NO DATA"

        def connect():
            st["connects"] += 1
            return None if st["connects"] < 3 else connected_elm(responder)[1]

        def sleep(ms):
            sleeps.append(ms)
            if len(sleeps) == 6:
                st["ecu"] = True

        store = SessionStore(os.path.join(self.tmp, "sessions"), StepClock(50))
        rec = AutoRecorder(
            connect, store, DiscoveryCache(os.path.join(self.tmp, "c.properties")),
            lambda: AutoSettings(idle_retry_ms=1000, ecu_poll_ms=1000, close_after_silence_ms=60_000),
            lambda: st["enabled"], sleep=sleep,
            timing=lambda cfg: CrankTiming(pid_timeout_ms=50, did_timeout_ms=50, silent_poll_ms=1000,
                                           reconnect_delays_ms=(1,), close_after_silence_ms=cfg.close_after_silence_ms),
            on_report=lambda s, r: st.update(enabled=False))
        rec.run_loop()
        (s,) = store.list()
        self.assertEqual("auto", s.kind)
        self.assertEqual(STATUS_COMPLETE, s.status)
        self.assertIn("ECU sem resposta por mais de 1 min", s.end_reason)
        self.assertGreaterEqual(sum(1 for r in wide_rows(s.dir) if r["Rotação (rpm)"] == "850"), 15)
        self.assertTrue(os.path.exists(os.path.join(s.dir, "falhas.csv")))
        self.assertGreaterEqual(st["connects"], 3)

    def test_uses_full_scan_when_available(self):
        cache = DiscoveryCache(os.path.join(self.tmp, "c.properties"))
        cache.save(Capabilities("6", {0x0C, 0x0B}, ["2030"], {}, None, "x"), SLOT_FULL)
        _, elm = connected_elm(lambda c: rpm(800) if c == "010C" else "NO DATA")
        store = SessionStore(os.path.join(self.tmp, "sessions"))
        st = {"enabled": True}
        rec = AutoRecorder(lambda: None, store, cache, AutoSettings, lambda: st["enabled"])
        t = threading.Timer(0.3, lambda: st.update(enabled=False))
        t.start()
        rec.record(elm)
        t.join()
        (s,) = store.list()
        head = parse_csv(os.path.join(s.dir, "dados.csv"))[0]
        self.assertTrue(any(h.startswith("Pressao coletor") for h in head), head)
        self.assertTrue(any(h.startswith("Inlet camshaft dephaser set point") for h in head), head)
        self.assertEqual("completo", props(s.dir)["perfil"])

    def test_retention_deletes_old_and_oversized_but_keeps_current(self):
        root = os.path.join(self.tmp, "sessions")
        now = time.time()

        def mk(name, age_days, size):
            d = os.path.join(root, name)
            os.makedirs(d)
            f = os.path.join(d, "dados.csv")
            with open(f, "wb") as fh:
                fh.write(b"\0" * size)
            t = now - age_days * 86400
            os.utime(f, (t, t))
            return d
        mk("a_velha", 10, 10)
        mk("b", 3, 600)
        mk("c", 2, 600)
        cur = mk("d_gravando", 1, 600)
        r = retention.prune(root, 7, 1300, now_ms=now * 1000, keep=[cur])
        self.assertEqual(["a_velha", "b"], r.deleted)
        self.assertTrue(os.path.exists(os.path.join(root, "c")) and os.path.exists(cur))
