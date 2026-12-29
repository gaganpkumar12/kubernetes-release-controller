from copy import deepcopy
from pathlib import Path
import gzip
import json
from datetime import timedelta
import shutil
import subprocess
import sys
import tempfile
import unittest

from promotion import stamp, verify_window, verify

ROOT = Path(__file__).resolve().parents[1]


class CompactTest(unittest.TestCase):
    def test_saved_promotion_and_rollback(self):
        folder = ROOT / "evidence/compact"
        report = verify(folder)
        self.assertEqual(report, json.loads((folder / "verification.json").read_text()))
        failed = json.loads((folder / "rejected/git-converged-audit.json").read_text())
        self.assertEqual(["ROLLED_BACK", "GIT_REVERT_RECORDED", "CONVERGED"],
                         [event["eventType"] for event in failed[-3:]])
        self.assertTrue(any(e["eventType"] == "FAIL" and e["details"]["stage"] == 100
                            and "LATENCY_BREACH" in e["details"]["decision"]["reasons"] for e in failed))
        self.assertEqual(failed[-1]["details"]["gitopsSha"],
                         json.loads((folder / "intent.json").read_text())["previousGitopsSha"])
        with tempfile.TemporaryDirectory() as tmp:
            copy = Path(tmp) / "evidence"
            shutil.copytree(folder, copy)
            path = copy / "promoted-audit.json"
            audit = json.loads(path.read_text())
            event = next(e for e in audit if e["eventType"] == "PASS")
            event["details"]["binding"]["runUid"] = "unrelated"
            path.write_text(json.dumps(audit))
            with self.assertRaises(ValueError):
                verify(copy)

    def test_saved_traffic_and_effects(self):
        folder = ROOT / "evidence/compact"
        report = verify(folder)
        counters = {}
        intervals = {}
        for stage in report["stages"]:
            weight, windows = stage["stage"], stage["windows"]
            intervals[weight] = (stamp(windows[0]["end"]) - timedelta(seconds=30), stamp(windows[-1]["end"]))
            counters[weight] = [0, 0, 0]
        with gzip.open(folder / "traffic.jsonl.gz") as stream:
            for line in stream:
                row = json.loads(line)
                weight = int(row["request_X-Release-Lab-Stage"].split("-")[1])
                self.assertEqual(200, row["DownstreamStatus"])
                counts = counters[weight]
                counts[0] += 1
                start, end = intervals[weight]
                if start <= stamp(row["StartUTC"]) < end:
                    counts[1] += 1
                    counts[2] += int("-canary-" in row["ServiceName"])
        for weight, (posted, routed, candidate) in counters.items():
            load = json.loads((folder / f"load-{weight}.json").read_text())
            effects = json.loads((folder / f"load-{weight}-effects.json").read_text())
            self.assertEqual(load["offered"] - load["dropped_before_dispatch"], posted)
            self.assertEqual(sum(load["http_codes"].values()), posted)
            for metric in ("accepted", "completed", "within_deadline"):
                self.assertEqual(posted, effects[metric])
            self.assertGreater(routed, 0)
            self.assertAlmostEqual(100 * candidate / routed, weight, delta=.01)
            if weight == 100:
                self.assertEqual(routed, candidate)

    @unittest.skipUnless(shutil.which("helm"), "helm is required for a rendered manifest comparison")
    def test_only_runtime_settings_and_local_tags_change(self):
        with tempfile.TemporaryDirectory() as tmp:
            original = ROOT / "gitops/envs/kind"
            profile = Path(tmp) / "profile"
            shutil.copytree(original, profile)
            subprocess.run([sys.executable, str(ROOT / "scripts/compact-profile.py"), str(profile)], check=True)

            def render(app, folder):
                manifest = subprocess.check_output([
                    "helm", "template", app, str(ROOT / "deploy/charts" / app),
                    "--set-string", "image.revision=sha256:" + "a" * 64,
                    "-f", str(folder / (app + ".yaml"))], text=True)
                return [line.replace(":compact\"", ":stable\"") for line in manifest.splitlines()
                        if not any(f"name: {key}," in line for key in
                                   ("JAVA_TOOL_OPTIONS", "SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE"))]

            for app in ("orders", "fulfillment", "control-plane"):
                self.assertEqual(render(app, original), render(app, profile), app)

    def test_window_rejects_short_samples_and_threshold_regressions(self):
        http = dict(attempts=500, p95Millis=170, serverErrors=0, telemetryAgeSeconds=3)
        business = dict(attempted=100, completedByDeadline=99, unavailable=0)
        w = dict(start="2026-01-01T00:00:00Z", end="2026-01-01T00:00:30Z", ready=True,
                 observedWeight=5, probeTelemetry=True, collectedAt="2026-01-01T00:00:38Z",
                 canary=http.copy(), stable=http.copy(), canaryBusiness=business.copy(), stableBusiness=business.copy())
        detail = {"context": {"now": w["collectedAt"], "weight": 5, "benchmark": False,
                              "verifiedSince": w["start"]}, "evidence": w}
        self.assertEqual(500, verify_window(detail, 5, None)["samples"])
        for component, key, value in (("stable", "attempts", 499), ("canary", "p95Millis", 213),
                                      ("stable", "p95Millis", 251), ("canary", "serverErrors", 2),
                                      ("stable", "telemetryAgeSeconds", 13), ("canaryBusiness", "attempted", 99),
                                      ("stableBusiness", "completedByDeadline", 98)):
            bad = deepcopy(detail)
            bad["evidence"][component][key] = value
            with self.assertRaises(ValueError, msg=key):
                verify_window(bad, 5, None)


if __name__ == "__main__":
    unittest.main()
