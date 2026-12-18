import os
import time
import unittest
from dataclasses import replace

from carscan import crank, discovery
from carscan.discovery import Capabilities, DiscoveryCache
from tests.support import TmpCase, can, connected_elm, did


class DiscoveryTest(TmpCase):
    def test_finds_responding_dids_and_keeps_reason_for_the_others(self):
        def ecu(c):
            return {"222016": did("2016", 0), "222005": did("2005", 0x04, 0xB0),
                    "22200E": can("7E8", 0x7F, 0x22, 0x31)}.get(c, "NO DATA")
        _, elm = connected_elm(ecu)
        c = discovery.run(elm, timeout_ms=50)
        self.assertEqual(["2016", "2005"], c.dids)
        self.assertEqual("NEGATIVE_RESPONSE NRC 0x31", c.failed["200E"])
        self.assertEqual("NO_DATA", c.failed["2014"].split(" ")[0])

    def test_t20_slow_dids_do_not_block_preparation_beyond_budget(self):
        _, elm = connected_elm(lambda c: None if c.startswith("22") else "NO DATA")
        t0 = time.time()
        c = discovery.run(elm, timeout_ms=50, budget_ms=150)
        took = time.time() - t0
        self.assertLess(took, 1.0, f"levou {took} s")
        self.assertEqual([], c.dids)
        self.assertIn("NAO_TESTADO", c.failed.values())
        self.assertTrue(any(v.startswith("TIMEOUT") for v in c.failed.values()))

    def test_cache_round_trip_per_protocol(self):
        path = os.path.join(self.tmp, "c.properties")
        cache = DiscoveryCache(path)
        self.assertIsNone(cache.get("6"))
        c = Capabilities("6", {0x0C, 0x42}, ["2016", "2005"], {"2014": "NO_DATA"}, "VF1XXX", "2026-12-18")
        cache.save(c)
        cache.save(replace(c, protocol="3", dids=[]))
        self.assertEqual(c, DiscoveryCache(path).get("6"))
        self.assertEqual([], cache.get("3").dids)

    def test_profile_reads_new_signals_when_supported_and_orders_by_priority(self):
        c = Capabilities("6", {0x0C, 0x42, 0x05}, ["2016", "2005", "200E", "FD8B"], {}, None, "x")
        self.assertEqual(["ATRV", "0142", "2016", "2005", "200E", "0105", "FD8B"], [ch.key for ch in crank.channels(c)])
        no_bitmap = [ch.key for ch in crank.channels(replace(c, pids=set()))]
        self.assertNotIn("0142", no_bitmap)
        self.assertIn("0105", no_bitmap)
