import unittest

from carscan import adapter_check as ac
from tests.support import FakeElm, init


def make(version, rejects=(), extra=lambda c: None):
    table = {"AT@1": "OBDII to RS232 Interpreter", "AT@2": "ABC123", "ATPPS": "00:FF F 01:FF F", "ATIGN": "ON",
             "ATRD": "00", "STI": "?", "0100": "7E8 06 41 00 BE 3E B8 11"}

    def resp(c):
        x = extra(c)
        if x is not None:
            return x
        if c in rejects:
            return "?"
        if c in ("ATI", "ATZ"):
            return f"ELM327 v{version}"
        return table.get(c) or init(c)
    fake = FakeElm(resp)
    e = fake.elm()
    e.init()
    return fake, e


class AdapterCheckTest(unittest.TestCase):
    def test_nonexistent_version_is_certain_clone(self):
        r = ac.run(make("1.5")[1])
        self.assertEqual(ac.CLONE_CERTAIN, r.verdict)
        self.assertTrue(r.app_compatible)

    def test_rejecting_commands_of_claimed_version_is_likely_clone(self):
        r = ac.run(make("2.1", rejects={"ATPPS", "ATIGN"})[1])
        self.assertEqual(ac.CLONE_LIKELY, r.verdict)
        self.assertTrue(any("ATPPS" in f and "ATIGN" in f for f in r.findings), r.findings)

    def test_full_command_set_shows_no_clone_signs_without_claiming_genuine(self):
        r = ac.run(make("1.4b")[1])
        self.assertEqual(ac.NO_CLONE_SIGNS, r.verdict)
        self.assertIn("não prova que é original", "\n".join(r.lines()))

    def test_stn_chip_is_recognised(self):
        r = ac.run(make("1.4b", extra=lambda c: "STN1110 v4.0.1" if c == "STI" else None)[1])
        self.assertEqual(ac.STN, r.verdict)

    def test_never_writes_to_the_adapter(self):
        fake, e = make("1.5")
        ac.run(e)
        self.assertFalse(any((c.startswith("ATPP") and c != "ATPPS") or c.startswith("AT@3") or c.startswith("ATSD")
                             for c in fake.commands))

    def test_missing_renault_header_is_reported_as_incompatible(self):
        r = ac.run(make("1.5", rejects={"ATCRA7E8"})[1])
        self.assertFalse(r.app_compatible)
        self.assertIn("ATSH/ATCRA", "\n".join(r.lines()))


class LowPowerTest(unittest.TestCase):
    def test_accepted_adapter_is_reinitialized(self):
        fake, e = make("1.4b")
        r = ac.run(e, lp_wait_ms=1)
        self.assertEqual(ac.LP_ACCEPTED, r.low_power)
        after = fake.commands[fake.commands.index("ATLP") + 1:]
        self.assertIn("ATZ", after)
        self.assertIn("ATH1", after)
        self.assertTrue(any("ATLP" in l and "não grava nada" in l for l in r.lines()))

    def test_not_supported(self):
        r = ac.run(make("1.5", rejects={"ATLP"})[1], lp_wait_ms=1)
        self.assertEqual(ac.LP_NOT_SUPPORTED, r.low_power)
        self.assertTrue(any("não reconhece" in l for l in r.lines()))

    def test_without_wake_is_reported(self):
        st = {"asleep": False}
        fake, e = make("1.4b")
        awake = fake.responder

        def resp(c):
            if c == "ATLP":
                st["asleep"] = True
                return "OK"
            return None if st["asleep"] else awake(c)   # dormiu e nao acorda: silencio
        fake.responder = resp
        r = ac.run(e, lp_wait_ms=1)
        self.assertEqual(ac.LP_NO_WAKE, r.low_power)

    def test_never_writes_to_the_adapter(self):
        fake, e = make("1.4b")
        ac.run(e, lp_wait_ms=1)
        self.assertFalse(any((c.startswith("ATPP") and c != "ATPPS") or c.startswith("AT@3") or c.startswith("ATSD")
                             for c in fake.commands))
