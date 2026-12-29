"""Offline regression tests. No Kubernetes credentials or network privileges needed."""
from copy import deepcopy
import json
from pathlib import Path
import unittest
from unittest.mock import patch

from . import probe
from .monitor import Monitor
from .timeline import timeline
from .report import summarize, verify_trial, verify_route


class NetworkEvidenceTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        path = Path(__file__).resolve().parents[2] / "evidence/network/trials.json"
        cls.report = json.loads(path.read_text())

    def test_replay_all_trials(self):
        self.assertEqual(summarize(self.report), self.report["summary"])
        self.assertEqual(self.report["probe_interval_ms"], 200)
        self.assertEqual(self.report["socket_timeout_ms"], 600)
        for row in self.report["trials"]:
            times = verify_trial(row)
            self.assertGreater(times["repair_to_verified_ms"], times["repair_to_healthy_ms"])
            self.assertGreater(times["inject_to_healthy_ms"], times["detect_ms"])

    def test_monitor_rejects_silent_or_stale_scrape(self):
        # A stale series or a failed scrape must never stand in for recovery.
        monitor = Monitor.__new__(Monitor)
        monitor.totals = {"loss": [1, 1]}
        series = [{"metric": {"__name__": "up"}, "value": [0, "1"]}]
        for name, value in [("unresolved", 0), ("detected_total", 1), ("verified_total", 1)]:
            series.append({"metric": {"__name__": "network_drill_" + name, "fault": "loss"},
                           "value": [0, str(value)]})
        monitor.shell = lambda *_: json.dumps({"data": {"result": series}})
        self.assertTrue(monitor.observed(None))
        series[0]["value"][1] = "0"
        self.assertFalse(monitor.observed(None))
        series[0]["value"][1] = "1"
        series[-1]["value"][1] = "0"
        self.assertFalse(monitor.observed(None))
        series.pop()
        self.assertFalse(monitor.observed(None))

    def test_alerts_cover_business_recovery(self):
        folder = Path(__file__).resolve().parents[2] / "evidence/network"
        monitored = json.loads((folder / "alerts.json").read_text())
        self.assertEqual(timeline(monitored) + "\n", (folder / "timeline.md").read_text())
        row = monitored["trials"][0]
        row["prometheus"]["resolved_observed_utc"] = row["verified_utc"]
        with self.assertRaisesRegex(RuntimeError, "chronology"):
            timeline(monitored)
        del row["prometheus"]
        with self.assertRaisesRegex(RuntimeError, "Missing alert"):
            timeline(monitored)

    def test_initial_k3s_route_timings(self):
        path = Path(__file__).resolve().parents[2] / "evidence/network/initial-k3s.json"
        rows = json.loads(path.read_text())["trials"]
        self.assertEqual([r["case"] for r in rows], list(probe.CASES) * 3)
        for row in rows:
            verify_route(row)

    def test_missing_round_or_duplicate_order(self):
        incomplete = deepcopy(self.report)
        incomplete["trials"].pop()
        with self.assertRaises(RuntimeError):
            summarize(incomplete)
        duplicate = deepcopy(self.report)
        duplicate["trials"][0]["order"] = duplicate["baseline_order"]
        with self.assertRaises(RuntimeError):
            summarize(duplicate)

    def test_diagnosis_needs_independent_evidence(self):
        edits = [("dns", "service_ip_healthy", False), ("connections", "limit_restored", False),
                 ("connections", "connected_sockets", 0), ("loss", "drops", {"tcp": 0}),
                 ("endpoints", "ready_during", 1), ("endpoints", "ready_after", 0)]
        for case, key, value in edits:
            row = deepcopy(next(r for r in self.report["trials"] if r["case"] == case))
            row["evidence"][key] = value
            with self.subTest(case=case, key=key), self.assertRaises(RuntimeError):
                verify_trial(row)

    def test_rejects_single_failure_partial_recovery_and_unverified_effect(self):
        for edit in ("fault", "recovery", "timestamp", "effect"):
            row = deepcopy(self.report["trials"][0])
            if edit in ("fault", "recovery"):
                last = [s for s in row["samples"] if s["phase"] == edit][-1]
                last["result"] = "ok" if edit == "fault" else "timeout"
            elif edit == "timestamp":
                row["detected_us"] += 1
            else:
                row["artifact_count"] = 2
            with self.subTest(edit=edit), self.assertRaises(RuntimeError):
                verify_trial(row)

    def test_cleanup_on_probe_exception(self):
        facts = {}
        with patch.object(probe, "iptables", return_value="unchanged") as rules:
            with self.assertRaisesRegex(RuntimeError, "interrupted"):
                with probe.drop("10.43.0.10", 53, ("udp", "tcp"), facts):
                    raise RuntimeError("interrupted")
            operations = [c.args for c in rules.call_args_list]
            added = [args[1:] for args in operations if args[0] == "-I"]
            removed = [args[1:] for args in operations if args[0] == "-D"]
            self.assertEqual(len(added), 2)
            self.assertEqual(added[::-1], removed)
            self.assertTrue(facts["rules_restored"])


if __name__ == "__main__":
    unittest.main()
