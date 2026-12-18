import locale
import os

from carscan.elm import QueryStatus
from carscan.session import STATUS_INCOMPLETE, Cell, Column, SessionStore
from tests.support import TmpCase, events, parse_csv, props, wide_rows

COLS = [Column("a", "Sinal A", "V"), Column("b", "Throttle position, reference", "%"), Column("c", 'Texto "com aspas"', "")]


class SessionTest(TmpCase):
    def test_t14_killed_during_capture_is_recovered_as_incomplete(self):
        store = SessionStore(self.tmp)
        s = store.start("partida", COLS)
        for i in range(10):
            s.row({"a": Cell(12.0 + i / 10.0, QueryStatus.OK)})
        s.toggle_attempt()
        s.row({"a": Cell(9.5, QueryStatus.OK)})
        # programa morto aqui: nada de close()
        again = SessionStore(self.tmp)
        rec = again.recover_incomplete()
        self.assertEqual(1, len(rec))
        self.assertEqual(STATUS_INCOMPLETE, rec[0].status)
        self.assertEqual(STATUS_INCOMPLETE, props(s.dir)["status"])
        rows = wide_rows(s.dir)
        self.assertEqual(11, len(rows))
        self.assertEqual("9.5", rows[-1]["Sinal A (V)"])
        self.assertEqual("T1", rows[-1]["tentativa"])
        self.assertEqual("SESSION_RECOVERED", events(s)[-1][2])
        self.assertEqual([], again.recover_incomplete())
        self.assertEqual([s.dir], [x.dir for x in again.unexported_incomplete()])
        again.mark_exported(s.dir)
        self.assertEqual([], again.unexported_incomplete())

    def test_sessions_are_never_overwritten(self):
        store = SessionStore(self.tmp)
        a = store.start("partida", COLS)
        a.close("ok")
        b = store.start("partida", COLS)
        b.close("ok")
        self.assertNotEqual(a.dir, b.dir)
        self.assertEqual(2, len(store.list()))

    def test_t19_csv_is_the_same_in_any_locale(self):
        outs = []
        for loc in ("pt_BR.UTF-8", "C"):
            try:
                locale.setlocale(locale.LC_ALL, loc)
            except locale.Error:
                pass
            s = SessionStore(self.new_folder()).start("aovivo", COLS)
            s.row({"a": Cell(12.345, QueryStatus.OK), "b": Cell(3.5, QueryStatus.OK), "c": Cell('x,y "z"', QueryStatus.OK)})
            s.close("ok")
            outs.append([{k: v for k, v in r.items() if k not in ("hora", "ms")} for r in wide_rows(s.dir)])
        locale.setlocale(locale.LC_ALL, "C")
        self.assertEqual(outs[0], outs[1])
        r = outs[0][0]
        self.assertEqual("12.345", r["Sinal A (V)"])  # 3 casas: preserva 0,001 V
        self.assertEqual("3.5", r["Throttle position, reference (%)"])
        self.assertEqual('x,y "z"', r['Texto "com aspas"'])
        self.assertEqual("OK", r["c_status"])

    def test_missing_cell_is_not_sampled_not_zero(self):
        s = SessionStore(self.tmp).start("aovivo", COLS)
        s.row({"b": Cell(None, QueryStatus.NO_DATA)})
        s.close("ok")
        r = wide_rows(s.dir)[0]
        self.assertEqual("", r["Sinal A (V)"])
        self.assertEqual("NOT_SAMPLED", r["a_status"])
        self.assertEqual("NO_DATA", r["b_status"])

    def test_unknown_column_is_rejected(self):
        s = SessionStore(self.tmp).start("aovivo", COLS)
        with self.assertRaises(ValueError):
            s.row({"zz": Cell(1, QueryStatus.OK)})
        s.close("ok")

    def test_properties_survive_special_characters(self):
        s = SessionStore(self.tmp).start("aovivo", COLS, {"port": "socket://192.168.0.10:35000", "adapter": "ELM327 v1.5"})
        s.close("conexão perdida: a=b")
        p = props(s.dir)
        self.assertEqual("socket://192.168.0.10:35000", p["port"])
        self.assertEqual("conexão perdida: a=b", p["end_reason"])
        self.assertEqual("COMPLETE", p["status"])
