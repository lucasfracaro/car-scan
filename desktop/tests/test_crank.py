"""Testes T01-T09, T13, T15, T16 e T20 do relatorio, com um ELM327 simulado."""
import os

from carscan import crank
from carscan.crank import CrankCapture
from carscan.obd import fmt
from carscan.session import STATUS_COMPLETE, STATUS_INCOMPLETE, SYSTEM_CLOCK, Outcome, SessionStore
from tests.support import (FAST, StepClock, StopAfter, TmpCase, can, caps, connected_elm, did, events, long_rows,
                           parse_csv, props, rpm, sampled, until_rows, wide_rows)

DIDS = ["2016", "2014", "2161", "2162"]


def ecu(v=0.0):
    table = {"0105": can("7E8", 0x41, 0x05, 0x82), "010F": can("7E8", 0x41, 0x0F, 0x46),
             "0142": can("7E8", 0x41, 0x42, 0x2E, 0xE0), "222016": did("2016", 0x00), "222014": did("2014", 0x00),
             "222161": did("2161", 0x01), "222162": did("2162", 0x00, 0x05)}
    return lambda c: rpm(v) if c == "010C" else table.get(c, "NO DATA")


def attempt_between(s, start, end, outcome=None):
    st = {"cycle": 0}

    def cb(_):
        st["cycle"] += 1
        if st["cycle"] == start - 1:
            s.toggle_attempt()
        if st["cycle"] == end:
            s.toggle_attempt()
            if outcome:
                s.set_outcome(s.last_attempt.id, outcome)
    return cb


def text_of(report):
    return "\n".join(report.summary())


class CrankCaptureTest(TmpCase):
    def capture(self, elm, dids=DIDS, clock=SYSTEM_CLOCK, reconnect=None, pids=(0x0C, 0x05, 0x0F)):
        c = caps(dids, pids)
        s = SessionStore(self.tmp, clock).start("partida", crank.columns(c))
        return s, CrankCapture(elm, s, c, FAST, reconnect)

    def test_t01_valid_zero_rpm_without_attempt_gives_no_diagnosis(self):
        _, elm = connected_elm(ecu(0.0))
        s, cap = self.capture(elm)
        t = text_of(cap.run(until_rows(s, 5)))
        self.assertIn("Nenhuma tentativa de partida foi marcada", t)
        self.assertNotIn("CKP", t)
        self.assertNotIn("igual a 0", t)
        self.assertEqual(5, len(wide_rows(s.dir)))

    def test_t02_valid_zero_rpm_during_attempt_is_an_indication_with_caveat(self):
        _, elm = connected_elm(ecu(0.0))
        s, cap = self.capture(elm)
        t = text_of(cap.run(until_rows(s, 6), attempt_between(s, 2, 5)))
        self.assertIn("RPM válida igual a 0", t)
        self.assertIn("indício", t)
        self.assertIn("antes de trocar peças", t)
        self.assertEqual(["", "T1", "T1", "T1", "T1", ""], [r["tentativa"] for r in wide_rows(s.dir)])

    def test_t03_rpm_no_data_or_timeout_is_never_zero(self):
        n = {"i": 0}
        base = ecu()

        def resp(c):
            if c == "010C":
                n["i"] += 1
                return "NO DATA" if n["i"] % 2 == 1 else None
            return base(c)
        _, elm = connected_elm(resp)
        s, cap = self.capture(elm)
        t = text_of(cap.run(until_rows(s, 6), attempt_between(s, 2, 5)))
        self.assertIn("RPM indisponível", t)
        self.assertIn("NO_DATA", t)
        self.assertIn("TIMEOUT", t)
        self.assertIn("NÃO é RPM zero", t)
        self.assertNotIn("igual a 0", t)
        rows = wide_rows(s.dir)
        self.assertTrue(all(r["Rotação (rpm)"] == "" for r in rows))
        self.assertEqual({"NO_DATA", "TIMEOUT"}, {r["rpm_status"] for r in rows})
        self.assertTrue(any(r["status"] == "NO_DATA" and r["resposta_bruta"] == "NO DATA"
                            for r in long_rows(s.dir) if r["sinal"] == "rpm"))

    def test_t04_missing_middle_did_keeps_columns_aligned(self):
        base = ecu()
        _, elm = connected_elm(lambda c: "NO DATA" if c == "222014" else base(c))
        s, cap = self.capture(elm)
        cap.run(until_rows(s, 10))
        head = parse_csv(os.path.join(s.dir, "dados.csv"))[0]
        self.assertEqual(4 + 2 * len(crank.columns(caps(DIDS))), len(head))
        rows = wide_rows(s.dir)
        (r2014,) = sampled(rows, "did_2014_0_8")
        self.assertEqual("", r2014["Camshaft top dead center synchronization"])
        self.assertEqual("NO_DATA", r2014["did_2014_0_8_status"])
        self.assertEqual("NOT_SAMPLED", r2014["did_2161_0_8_status"])
        self.assertEqual("1", sampled(rows, "did_2161_0_8")[0]["Top dead center sensor signal"])
        self.assertEqual("5", sampled(rows, "did_2162_0_16")[0]["Crankshaft sync loss counter"])
        self.assertEqual("0", sampled(rows, "did_2016_0_8")[0]["Crankshaft synchronization"])

    def test_t05_partial_renault_response_keeps_valid_values_and_flags_missing(self):
        base = ecu()
        over = {"222162": did("2162", 0x00), "222161": can("7E8", 0x7F, 0x22, 0x31)}
        _, elm = connected_elm(lambda c: over.get(c) or base(c))
        s, cap = self.capture(elm)
        cap.run(until_rows(s, 10))
        rows = wide_rows(s.dir)
        self.assertEqual("PARSE_ERROR", sampled(rows, "did_2162_0_16")[0]["did_2162_0_16_status"])
        self.assertEqual("NEGATIVE_RESPONSE", sampled(rows, "did_2161_0_8")[0]["did_2161_0_8_status"])
        self.assertEqual("0", sampled(rows, "did_2016_0_8")[0]["Crankshaft synchronization"])
        self.assertEqual("90", sampled(rows, "temp_agua")[0]["Temp. água (°C)"])
        self.assertTrue(any(r["sinal"] == "did_2161_0_8" and r["erro"] == "NRC 0x31" for r in long_rows(s.dir)))

    def test_t06_timeout_after_several_readings_preserves_data_and_logs_event(self):
        n = {"rpm": 0}
        base = ecu(850.0)

        def resp(c):
            if c == "010C":
                n["rpm"] += 1
            return "NO DATA" if n["rpm"] > 10 else base(c)
        _, elm = connected_elm(resp)
        s, cap = self.capture(elm)
        report = cap.run(until_rows(s, 14))
        rows = wide_rows(s.dir)
        self.assertEqual(14, len(rows))
        self.assertTrue(all(r["Rotação (rpm)"] == "850" and r["rpm_status"] == "OK" for r in rows[:10]))
        self.assertTrue(all(r["rpm_status"] == "NO_DATA" and r["Rotação (rpm)"] == "" for r in rows[10:]))
        self.assertTrue(all(r["tensao_adaptador_status"] == "OK" for r in rows[13:]))
        self.assertIn("ECU_SILENT", [e[2] for e in events(s)])
        self.assertTrue(report.complete)
        self.assertEqual(STATUS_COMPLETE, props(s.dir)["status"])

    def test_t07_port_drop_without_reconnect_preserves_file_and_marks_incomplete(self):
        n = {"rpm": 0}
        base = ecu(200.0)
        ref = {}

        def resp(c):
            if c == "010C":
                n["rpm"] += 1
                if n["rpm"] == 6:
                    ref["fake"].disconnected = True
            return base(c)
        ref["fake"], elm = connected_elm(resp)
        s, cap = self.capture(elm)
        report = cap.run(lambda: True, attempt_between(s, 2, 100))
        self.assertFalse(report.complete)
        self.assertIn("conexão perdida", report.end_reason)
        rows = wide_rows(s.dir)
        self.assertEqual(6, len(rows))
        self.assertTrue(all(r["Rotação (rpm)"] == "200" for r in rows[:5]))
        self.assertEqual("TRANSPORT_ERROR", rows[-1]["rpm_status"])
        ev = [e[2] for e in events(s)]
        self.assertIn("DISCONNECT", ev)
        self.assertEqual("SESSION_END", ev[-1])
        self.assertEqual(STATUS_INCOMPLETE, props(s.dir)["status"])
        self.assertIn("A ECU informou rotação", text_of(report))

    def test_t07_reconnects_with_limited_policy_and_keeps_same_session(self):
        n = {"rpm": 0, "rc": 0}
        base = ecu(200.0)
        ref = {}

        def resp(c):
            if c == "010C":
                n["rpm"] += 1
                if n["rpm"] == 4:
                    ref["fake"].disconnected = True
            return base(c)
        ref["fake"], elm = connected_elm(resp)

        def reconnect():
            n["rc"] += 1
            return None if n["rc"] < 2 else connected_elm(ecu(300.0))[1]
        s, cap = self.capture(elm, reconnect=reconnect)
        report = cap.run(until_rows(s, 10))
        self.assertTrue(report.complete)
        self.assertEqual(1, report.reconnects)
        self.assertEqual(2, n["rc"])
        ev = [e[2] for e in events(s)]
        for k in ("DISCONNECT", "RECONNECT_ATTEMPT", "RECONNECTED"):
            self.assertIn(k, ev)
        self.assertEqual("300", wide_rows(s.dir)[-1]["Rotação (rpm)"])
        self.assertEqual(STATUS_COMPLETE, props(s.dir)["status"])

    def test_t07_reconnect_gives_up_after_limit(self):
        ref = {}
        base = ecu()

        def resp(c):
            if c == "010C":
                ref["fake"].disconnected = True
            return base(c)
        ref["fake"], elm = connected_elm(resp)
        calls = []
        s, cap = self.capture(elm, reconnect=lambda: calls.append(1))
        report = cap.run(lambda: True)
        self.assertFalse(report.complete)
        self.assertEqual(len(FAST.reconnect_delays_ms), len(calls))
        self.assertEqual(STATUS_INCOMPLETE, props(s.dir)["status"])

    def test_t08_ecu_silent_with_key_off_and_back_is_a_normal_key_cycle(self):
        n = {"rpm": 0}
        base = ecu(0.0)

        def resp(c):
            if c == "010C":
                n["rpm"] += 1
            return "NO DATA" if 6 <= n["rpm"] <= 15 else base(c)
        _, elm = connected_elm(resp)
        s, cap = self.capture(elm)
        report = cap.run(until_rows(s, 25))
        ev = [e[2] for e in events(s)]
        self.assertIn("ECU_SILENT", ev)
        self.assertIn("ECU_RESPONDING", ev)
        self.assertNotIn("ECU_LOST_DURING_ATTEMPT", ev)
        t = text_of(report)
        self.assertIn("não lê o estado da chave", t)
        self.assertIn("com a chave desligada isso é esperado", t)
        self.assertNotIn("ATENÇÃO", t)
        silent = [r for r in wide_rows(s.dir) if r["rpm_status"] == "NO_DATA"]
        self.assertTrue(all(r["did_2016_0_8_status"] == "NOT_SAMPLED" for r in silent[3:]))

    def test_t09_ecu_silent_during_attempt_raises_alert_and_probes(self):
        n = {"rpm": 0}
        base = ecu(0.0)

        def resp(c):
            if c == "010C":
                n["rpm"] += 1
            return "NO DATA" if n["rpm"] >= 5 and not c.startswith("AT") else base(c)
        fake, elm = connected_elm(resp)
        s, cap = self.capture(elm)
        before = len(fake.commands)
        report = cap.run(until_rows(s, 12), attempt_between(s, 3, 100))
        ev = events(s)
        self.assertTrue(any(e[2] == "ECU_LOST_DURING_ATTEMPT" and e[3] == "T1" for e in ev))
        (probe,) = [e for e in ev if e[2] == "ECU_PROBE"]
        self.assertTrue(probe[4].startswith("0100 NO_DATA"), probe[4])
        self.assertIn("cabeçalho reenviado OK", probe[4])
        cmds = fake.commands[before:]
        self.assertIn("0100", cmds)
        self.assertIn("ATSH7E0", cmds)
        t = text_of(report)
        self.assertIn("ATENÇÃO: a ECU parou de responder (010C e 0100, confirmado) durante esta tentativa", t)
        self.assertIn("Não conclui defeito da ECU", t)

    def test_t13_stop_in_the_middle_of_a_cycle_writes_complete_row_and_closes_file(self):
        _, elm = connected_elm(ecu())
        s, cap = self.capture(elm)
        report = cap.run(StopAfter(1))
        self.assertTrue(report.complete)
        (row,) = wide_rows(s.dir)
        self.assertEqual("OK", row["rpm_status"])
        self.assertEqual("NOT_SAMPLED", row["tensao_adaptador_status"])
        self.assertEqual("NOT_SAMPLED", row["did_2162_0_16_status"])
        self.assertEqual(STATUS_COMPLETE, props(s.dir)["status"])
        self.assertTrue(s.closed)

    def test_t15_good_start_with_transient_rpm_is_recorded_with_measured_rate(self):
        seq = [0, 0, 0, 150, 250, 600, 850, 850, 850, 850]
        i = {"n": 0}
        base = ecu()

        def resp(c):
            if c == "010C":
                v = seq[min(i["n"], len(seq) - 1)]
                i["n"] += 1
                return rpm(v)
            return base(c)
        _, elm = connected_elm(resp)
        s, cap = self.capture(elm, clock=StepClock(5))
        report = cap.run(until_rows(s, 10), attempt_between(s, 2, 8, Outcome.STARTED))
        self.assertEqual([fmt(float(v)) for v in seq], [r["valor"] for r in long_rows(s.dir) if r["sinal"] == "rpm"])
        t = text_of(report)
        self.assertIn("marcada como PEGOU", t)
        self.assertIn("Rotação registrada (máximo 850 rpm", t)
        self.assertIn("por segundo", t)
        self.assertNotIn("Resolução baixa", t)

    def test_t15_without_outcome_nothing_is_presumed(self):
        _, elm = connected_elm(ecu(850.0))
        s, cap = self.capture(elm)
        t = text_of(cap.run(until_rows(s, 5), attempt_between(s, 2, 4)))
        self.assertIn("resultado não marcado", t)
        self.assertNotIn("partida boa para comparar", t)

    def test_t15_low_rate_is_flagged(self):
        _, elm = connected_elm(ecu(850.0))
        s, cap = self.capture(elm, clock=StepClock(400))
        self.assertIn("Resolução baixa", text_of(cap.run(until_rows(s, 6), attempt_between(s, 2, 5))))

    def test_t16_sync_counter_change_is_logged_with_raw_sequence(self):
        counter = [5, 5, 7]
        n = {"i": 0}
        base = ecu()

        def resp(c):
            if c == "222162":
                v = counter[min(n["i"], 2)]
                n["i"] += 1
                return did("2162", 0x00, v)
            return base(c)
        _, elm = connected_elm(resp)
        s, cap = self.capture(elm, clock=StepClock(50))
        report = cap.run(lambda: n["i"] < 3)
        self.assertEqual(["5 -> 7"], [e[4] for e in events(s) if e[2] == "SYNC_COUNTER_CHANGE"])
        self.assertEqual([5.0, 7.0], [p.value for p in report.loss_counter])  # primeiro valor e cada mudança
        self.assertIn("mudou de 5 para 7", text_of(report))

    def test_t16_sync_counter_decrease_is_treated_as_reset_not_loss(self):
        n = {"i": 0}
        base = ecu()

        def resp(c):
            if c == "222162":
                n["i"] += 1
                return did("2162", 0x00, 0x09 if n["i"] == 1 else 0x01)
            return base(c)
        _, elm = connected_elm(resp)
        s, cap = self.capture(elm, clock=StepClock(50))
        t = text_of(cap.run(lambda: n["i"] < 3))
        self.assertIn("diminuiu", t)
        self.assertNotIn("mudou de", t)
        self.assertTrue(any(e[2] == "SYNC_COUNTER_CHANGE" and "possível reinício" in e[4] for e in events(s)))

    def test_t20_failing_did_is_backed_off_so_rpm_keeps_its_rate(self):
        base = ecu(850.0)
        _, elm = connected_elm(lambda c: "NO DATA" if c == "222014" else base(c))
        s, cap = self.capture(elm, clock=StepClock(10))
        report = cap.run(until_rows(s, 400))
        self.assertEqual(400, report.rpm_total)
        ok, bad = report.channel_reads["2016"], report.channel_reads["2014"]
        self.assertLess(bad * 3, ok, f"2016={ok} 2014={bad}")

    def test_ecu_voltage_0142_is_read_when_supported(self):
        _, elm = connected_elm(ecu(0.0))
        s, cap = self.capture(elm, pids=(0x0C, 0x42, 0x05, 0x0F))
        report = cap.run(until_rows(s, 6))
        self.assertEqual("12", sampled(wide_rows(s.dir), "tensao_ecu")[0]["Tensão ECU 0142 (V)"])
        self.assertIn("Tensão mínima informada pela ECU (0142) em toda a gravação: 12 V", text_of(report))
