"""Leitura rapida (atalhos medidos) e modo Renault como leitura completa por prioridade (FastReadTest.kt)."""
import time

from carscan import discovery, fast_read, obd
from carscan.crank import CrankCapture, columns
from carscan.elm import QueryStatus, ReadSpeed
from carscan.obd import RENAULT_BY_DID
from carscan.session import SessionStore
from tests.support import FAST, TmpCase, can, caps, connected_elm, events, long_rows, sampled, until_rows, wide_rows


class Car:
    """Central e adaptador com tempo: cada pedido custa answer s; sem o numero de respostas, mais wait s de espera.
    hint/multi = o que o adaptador/central aceitam; cut = clone que conta errado e corta respostas longas."""

    def __init__(self, hint, multi, cut=False, answer=.001, wait=.004, rpm=lambda: 800, sync=lambda: 1):
        self.hint, self.multi, self.cut, self.answer, self.wait, self.rpm, self.sync = hint, multi, cut, answer, wait, rpm, sync

    def payload(self, did):
        if did in ("2016", "2014"):
            return [self.sync()]
        return [int(did[2:], 16)] * max((s.bix + s.len + 7) // 8 for s in RENAULT_BY_DID[did])

    def __call__(self, cmd):
        time.sleep(self.answer)
        counted = len(cmd) % 2 == 1
        if counted and not self.hint:
            return "?"
        body = cmd[:-1] if counted else cmd
        if not counted:
            time.sleep(self.wait)
        if body == "010C":
            raw = int(self.rpm() * 4)
            b = [0x41, 0x0C, raw >> 8, raw & 0xFF]
        elif body == "0105":
            b = [0x41, 0x05, 0x82]
        elif body.startswith("22"):
            dids = [body[i:i + 4] for i in range(2, len(body), 4)]
            if any(d not in RENAULT_BY_DID for d in dids):
                b = [0x7F, 0x22, 0x31]
            elif len(dids) > 1 and not self.multi:
                b = [0x7F, 0x22, 0x13]
            else:
                b = [0x62]
                for d in dids:
                    b += [int(d[:2], 16), int(d[2:], 16)] + self.payload(d)
        else:
            return "NO DATA"
        lines = self.frames(b)
        return "\r".join(lines[:1] if counted and self.cut else lines)

    @staticmethod
    def frames(b):
        def hx(x):
            return "7E8 " + " ".join(f"{v:02X}" for v in x)
        if len(b) <= 7:
            return [hx([len(b)] + b)]
        rest = b[6:]
        return [hx([0x10 | len(b) >> 8, len(b) & 0xFF] + b[:6])] + [
            hx([0x20 | (n + 1) & 0xF] + rest[i:i + 7]) for n, i in enumerate(range(0, len(rest), 7))]


LENS = {"2016": 1, "2005": 2, "2162": 2}
ALL = list(RENAULT_BY_DID)


class FastReadTest(TmpCase):
    def session(self, c):
        return SessionStore(self.new_folder()).start("renault", columns(c, True), {})

    def test_uses_both_shortcuts_when_they_work_and_are_faster(self):
        _, elm = connected_elm(Car(True, True))
        s = fast_read.measure(elm)
        self.assertTrue(s.measured and s.count_hint and s.multi_did and s.multi_hint, s.note)
        rs = obd.query_renault_multi(elm, list(LENS), LENS)
        self.assertEqual(list(LENS), [r.did for r in rs])
        for r in rs:
            self.assertEqual(obd.query_renault(elm, r.did).values, r.values)

    def test_adapter_that_rejects_the_count_stays_on_plain_requests(self):
        fake, elm = connected_elm(Car(False, False))
        s = fast_read.measure(elm)
        self.assertTrue(s.measured and not s.count_hint and not s.multi_did)
        fake.commands.clear()
        self.assertEqual(QueryStatus.OK, obd.query_renault(elm, "2016").status)
        self.assertEqual(["222016"], fake.commands)

    def test_clone_that_cuts_long_answers_does_not_use_the_count_on_them(self):
        _, elm = connected_elm(Car(True, True, cut=True))
        self.assertFalse(fast_read.measure(elm).multi_hint)
        self.assertIsNotNone(obd.query_renault_multi(elm, list(LENS), LENS))

    def test_count_is_never_sent_without_the_injection_header(self):
        fake, elm = connected_elm(Car(True, True))
        fast_read.measure(elm)
        obd.reset_headers(elm)
        fake.commands.clear()
        obd.query_pid(elm, 0x0C)
        self.assertEqual(["010C"], fake.commands)

    def test_pending_answer_is_repeated_without_the_count(self):
        fake, elm = connected_elm(lambda c: "7E8 03 7F 22 78" + ("" if c == "2220161" else "\r7E8 04 62 20 16 01"))
        obd.select_renault(elm)
        elm.speed = ReadSpeed(count_hint=True)
        self.assertEqual(QueryStatus.OK, obd.query_renault(elm, "2016").status)
        fake.commands.clear()
        obd.query_renault(elm, "2016")
        self.assertEqual(["222016"], fake.commands)

    def test_multi_answer_with_another_size_or_order_is_rejected(self):
        for bad in (can("7E8", 0x62, 0x20, 0x16, 1), can("7E8", 0x62, 0x20, 0x14, 1, 0x20, 0x16, 1), "NO DATA"):
            _, elm = connected_elm(lambda c: bad)
            self.assertIsNone(obd.query_renault_multi(elm, ["2016", "2014"], {"2016": 1, "2014": 1}))

    def test_complete_reading_fills_every_column_fast_and_repeats_what_changes(self):
        _, elm = connected_elm(Car(True, True))
        fast_read.measure(elm)
        s = self.session(caps(ALL, (0x0C, 0x05)))
        cap = CrankCapture(elm, s, caps(ALL, (0x0C, 0x05)), FAST, complete=True)
        cap.run(until_rows(s, 120))
        rows = wide_rows(s.dir)
        for c in s.columns:
            self.assertTrue(any(r[f"{c.id}_status"] == "OK" for r in rows[:55]), c.id)
        self.assertTrue(all(r["rpm_status"] == "OK" for r in rows))
        self.assertGreater(len(sampled(rows, "did_2016_0_8")), 4 * len(sampled(rows, "did_2457_0_16")))
        self.assertNotIn("...", cap.table())

    def test_complete_reading_works_with_the_engine_off_and_narrows_only_while_cranking(self):
        # motor parado: a central repete a ultima rotacao (283 rpm) com o sincronismo em 0
        start = time.monotonic()
        _, elm = connected_elm(Car(True, False, rpm=lambda: 283, sync=lambda: int(1.2 < time.monotonic() - start < 2.4)))
        elm.speed = ReadSpeed(count_hint=True, measured=True)
        obd.select_renault(elm)
        s = self.session(caps(ALL))
        CrankCapture(elm, s, caps(ALL), FAST, complete=True).run(lambda: time.monotonic() - start < 3.2)
        sw = [e[4] for e in events(s) if e[2] == "PROFILE_SWITCH"]
        self.assertEqual(2, len(sw), sw)
        self.assertTrue(sw[0].startswith("perfil de partida") and sw[1].startswith("perfil completo"))

    def test_marked_crank_in_renault_mode_reads_only_crank_signals(self):
        _, elm = connected_elm(Car(True, True))
        fast_read.measure(elm)
        s = self.session(caps(ALL))
        s.toggle_attempt()
        r = CrankCapture(elm, s, caps(ALL), FAST, complete=True).run(until_rows(s, 60))
        seen = {x["sinal"].split("_")[1] for x in long_rows(s.dir) if x["sinal"].startswith("did_")}
        self.assertTrue(seen and seen <= set(discovery.CRANK_DIDS), seen)
        self.assertGreater(r.attempt_coverage["T1"]["2016"][0], 0)

    def test_repeated_multi_failure_goes_back_to_one_signal_per_request(self):
        _, elm = connected_elm(Car(True, False))
        obd.select_renault(elm)
        elm.speed = ReadSpeed(count_hint=True, multi_did=True, measured=True)
        s = self.session(caps(ALL))
        CrankCapture(elm, s, caps(ALL), FAST, complete=True).run(until_rows(s, 60))
        self.assertFalse(elm.speed.multi_did)
        self.assertTrue(all(x["status"] == "OK" for x in long_rows(s.dir) if x["sinal"].startswith("did_")))

    def test_stopped_scan_is_marked_aborted(self):
        _, elm = connected_elm(Car(False, False, wait=0))
        left = iter([True] * 5)
        c = discovery.run(elm, full=True, keep_going=lambda: next(left, False))
        self.assertTrue(c.aborted)
        self.assertEqual(5, len(c.dids))
