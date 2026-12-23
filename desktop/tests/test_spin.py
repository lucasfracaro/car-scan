"""Giro reconhecido sozinho, foco na partida, falhas na hora e comparacao com a partida boa (SpinTest.kt)."""
import os
import time
from dataclasses import replace

from carscan import obd, spin
from carscan.crank import CrankCapture, columns
from carscan.elm import ReadSpeed
from carscan.session import SessionStore
from tests.support import FAST, TmpCase, can, caps, connected_elm, events, long_rows, parse_csv, props, rpm


def play(*steps):
    """Passos de 100 ms: (n, rpm, estado 0 parado / 1 sincronizado / 2 com bomba). Devolve os giros terminados."""
    w, ms, out = spin.SpinWatch(), 0, []
    for n, r, st in steps:
        for _ in range(n):
            ms += 100
            w.did(ms, "2016", int(st > 0))
            w.did(ms, "2014", int(st > 0))
            w.did(ms, "281C", int(st == 2))
            w.rpm(ms, r)
            s = w.update(ms, None, False)
            if s:
                out.append(s)
    return out


def car(t0, start, stop, starts, uch):
    def ecu(c):
        time.sleep(.002)
        ms = (time.monotonic() - t0) * 1000
        spinning = start <= ms <= stop
        run = starts and ms > stop
        on = int(spinning or run)
        if c == "010C":
            return rpm(850 if run else 262)
        if c in ("222016", "222014"):
            return can("7E8", 0x62, 0x20, int(c[-2:], 16), on)
        return {"03": can("7E8", 0x43, 1, 0x03, 0x35), "07": can("7E8", 0x47, 0), "17FF00": uch,
                "22281C": can("7E8", 0x62, 0x28, 0x1C, on if starts else 0), "222161": can("7E8", 0x62, 0x21, 0x61, on),
                "222005": can("7E8", 0x62, 0x20, 0x05, 0x04, 0x50 if spinning else 0xC4)}.get(c, "NO DATA")
    return ecu


class SpinTest(TmpCase):
    def test_failed_spin_like_the_recorded_ones(self):
        (s,) = play((20, 283.25, 0), (35, 267, 1), (20, 173.75, 0))
        self.assertEqual((spin.NOT_STARTED, "0", 267), (s.end, s.seen["281C"], s.rpm_min))
        self.assertIn("sinal da bomba ficou em 0, não pegou", spin.headline(s))

    def test_good_start_and_engine_shutdown_are_not_failures(self):
        r = play((20, 248.25, 0), (8, 248, 2), (60, 900, 2), (3, 300, 2), (30, 210, 0))
        self.assertEqual([(spin.STARTED, "1")], [(s.end, s.seen["281C"]) for s in r])

    def test_engine_that_fires_and_dies_did_not_start(self):
        (s,) = play((10, 0, 0), (10, 260, 2), (5, 700, 2), (20, 100, 0))
        self.assertEqual((spin.NOT_STARTED, 700), (s.end, s.rpm_max))

    def test_stale_high_rpm_does_not_hide_the_next_spin(self):
        self.assertEqual([spin.NOT_STARTED], [s.end for s in play((20, 850, 0), (2, 850, 1), (20, 260, 1), (10, 260, 0))])

    def test_comparison_names_what_changed_and_stays_careful(self):
        good = spin.GoodStart(os.path.join(self.tmp, "boa.properties"))
        base = spin.Spin("G1", 0, 1000, spin.STARTED, None, 248, 900, 10.7, 10.5, {"2016": "1", "2014": "1", "281C": "1", "202D": "0"})
        self.assertIsNone(good.get("7E8:X"))
        good.save("7E8:X", "2026-12-21T13:28:35.000-03:00", base)
        self.assertIsNone(good.get("7E8:Y"))
        bad = replace(base, end=spin.NOT_STARTED, min_ecu_volts=8.95, seen={**base.seen, "281C": "0", "202D": "1"})
        t = "\n".join(spin.lines(bad, good.get("7E8:X")))
        for part in ("partida boa de 2026-12-21 13:28", "sinal da bomba era 1, agora 0", "imobilizador (a confirmar) era 0, agora 1",
                     "falhas da UCH", "tensão da central caiu a 8,95 V", "não um diagnóstico"):
            self.assertIn(part, t)
        self.assertIn("Ainda não há partida boa", "\n".join(spin.lines(bad, None)))
        self.assertIn("sinal da bomba não lido", spin.headline(replace(bad, seen={"2016": "1"})))

    def capture(self, uch, starts, good):
        t0 = time.monotonic()
        fake, elm = connected_elm(lambda c: ecu(c))
        t0 = time.monotonic()
        ecu = car(t0, 1500, 2700, starts, uch)
        obd.select_renault(elm)
        elm.speed = ReadSpeed(measured=True)
        c = caps(["2016", "2014", "281C", "2161", "2005"])
        s = SessionStore(self.new_folder()).start("renault", columns(c, True), {})
        seen = []
        r = CrankCapture(elm, s, c, FAST, complete=True, dtc_snapshots=True, good_start=good,
                         on_spin=lambda sp, text: seen.append(text)).run(lambda: time.monotonic() - t0 < 5.6)
        return s, r, fake, seen

    def test_unmarked_failure_reads_faults_at_once_and_returns_to_the_injection(self):
        s, r, fake, seen = self.capture(can("765", 0x57, 1, 0x92, 0x11, 0x60), False, spin.GoodStart(os.path.join(self.tmp, "b")))
        sp = next(e for e in events(s) if e[2] == "SPIN_RESULT")
        faults = {f[3]: int(f[1]) for f in parse_csv(os.path.join(s.dir, "falhas.csv"))[1:] if f[2] == "falha_G1"}
        self.assertTrue({"03", "07", "UCH 17FF00"} <= set(faults), faults)
        self.assertLess(faults["UCH 17FF00"] - int(sp[1]), 2000)
        self.assertIn("injeção: P0335", seen[-1][-1])
        self.assertIn("UCH: B1211", seen[-1][-1])
        self.assertTrue(any(x.startswith("Giro G1") for x in r.summary()))
        self.assertIn("giro G1", props(s.dir)["protegida"])
        i = len(fake.commands) - fake.commands[::-1].index("ATSH745")
        self.assertIn("ATSH7E0", fake.commands[i:])
        self.assertFalse([c for c in fake.commands if c == "04" or c.startswith(("10", "14"))])
        during = {x["sinal"] for x in long_rows(s.dir) if 1900 <= int(x["ms"]) <= 2600}
        self.assertFalse([d for d in during if "2161" in d or d == "temp_agua"])
        self.assertTrue({"rpm", "did_281C_0_8"} <= during)

    def test_silent_uch_is_reported_as_no_answer(self):
        *_, seen = self.capture("NO DATA", False, None)
        self.assertIn("imobilizador/UCH: sem resposta", seen[-1][-1])

    def test_start_that_works_becomes_the_reference(self):
        good = spin.GoodStart(os.path.join(self.tmp, "b"))
        s, _, fake, _ = self.capture("NO DATA", True, good)
        self.assertEqual("1", good.get("7E8:4100BE3EB811").seen["281C"])
        self.assertNotIn("ATSH745", fake.commands)
        self.assertNotIn("protegida", props(s.dir))
