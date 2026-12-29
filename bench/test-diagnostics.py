import json
from pathlib import Path
import subprocess
import tempfile
import unittest

from diagnose import decisions, traffic

HERE = Path(__file__).resolve().parent


class DiagnosticsTest(unittest.TestCase):
    def test_server_histogram(self):
        from compare import server_latency
        base = {"0.005": 10, "0.25": 11, "+Inf": 20}
        self.assertEqual({"observed": 100, "p95_upper_ms": 250},
                         server_latency(base, {"0.005": 104, "0.25": 106, "+Inf": 120}))
        self.assertIsNone(server_latency(base, base))
        self.assertIsNone(server_latency(base, {"0.005": 0, "0.25": 95, "+Inf": 100}))
        self.assertIsNone(server_latency(base, {"0.005": 10, "0.25": 11, "+Inf": 120})["p95_upper_ms"])

    def test_native_evidence(self):
        from compare import server_latency
        for suite in ("poll-native", "inflight-cold", "inflight-ready"):
            base = HERE.parent / "evidence/diagnostics" / suite
            summary = json.loads((base / "summary.json").read_text())
            self.assertEqual(len(summary["trials"]), 2 * summary["settings"]["repeats"])
            for trial in summary["trials"]:
                folder = base / trial["run"]
                load = json.loads((folder / "load.json").read_text())
                driver = traffic(load)
                sql = json.loads((folder / "goodput.json").read_text())
                self.assertEqual(trial["passes"], sql["passes"])
                self.assertEqual(trial["accepted"], sql["cohorts"][0]["accepted"])
                self.assertEqual(trial["completed"], sql["cohorts"][0]["completed"])
                self.assertEqual(driver["posted"], sql["cohorts"][0]["posted"])
                self.assertEqual(driver["prefix"], sql["cohorts"][0]["prefix"])
                self.assertEqual(trial["max_inflight"], load["max_inflight"])
                if "server" in trial:
                    samples = json.loads((folder / "samples.json").read_text())
                    self.assertEqual(trial["server"], server_latency(samples[0]["orders_buckets"],
                                                                      samples[-1]["orders_buckets"]))

    def test_legacy_evidence(self):
        base = HERE.parent / "evidence/local/kind/healthy-standard"
        windows = []
        for run in json.loads((base / "summary.json").read_text()):
            path = base / run["attempt"]
            for load in path.glob("*load-5.json"):
                self.assertIsNone(traffic(json.loads(load.read_text()))["late"])
            windows += decisions(json.loads((path / "held-audit.json").read_text()), 5)
        counted = [w for w in windows if w["canary_count"] is not None]
        self.assertEqual(14, len(counted))
        self.assertEqual(347, max(w["canary_count"] for w in counted))
        self.assertTrue(all(w["decision"] == "WAIT" and not w["both_counts_sufficient"] for w in counted))

    def test_tagged_rollout(self):
        base = HERE.parent / "evidence/diagnostics/kind"
        raw = subprocess.check_output(["python3", str(HERE / "diagnose.py"), str(base / "load-5.json"),
                                       "--audit", str(base / "audit.json"), "--router", str(base / "traffic.jsonl.gz")])
        report = json.loads(raw)
        self.assertEqual(json.loads((base / "load-5-diagnostic.json").read_text()), report)
        self.assertEqual(719, report["router_observed"])
        self.assertEqual(35, sum(w["candidate"] for w in report["router_windows"]))
        self.assertEqual(0, report["dispatch_minus_router"])
        self.assertEqual(16081, report["drivers"][0]["inflight_full"])
        self.assertEqual(["STALE_EVIDENCE"], report["windows"][0]["reasons"])

    def test_slow_receiver(self):
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
        import threading
        import time

        received = []
        checks = []

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                checks.append(self.path)
                self.send_response(200)
                self.send_header("Content-Length", "0")
                self.end_headers()

            def do_POST(self):
                received.append((self.headers["X-Release-Lab-Stage"], self.headers["X-Release-Lab-Run"]))
                self.rfile.read(int(self.headers["Content-Length"]))
                time.sleep(.08)
                self.send_response(200)
                self.end_headers()

            def log_message(self, *args):
                pass

        with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as http:
            thread = threading.Thread(target=http.serve_forever, daemon=True)
            thread.start()
            try:
                raw = subprocess.check_output(["java", str(HERE / "OpenLoop.java"), "--target",
                    f"http://127.0.0.1:{http.server_port}", "--seconds", "2", "--max-inflight", "1",
                    "--rate", "100", "--lab-stage", "5", "--preconnect", "readiness"], timeout=40)
            finally:
                http.shutdown()
                thread.join()
        load = json.loads(raw)
        results = traffic(load)
        self.assertEqual(["/actuator/health/readiness"] * 4, checks)
        self.assertTrue(load["preconnected"])
        self.assertEqual(results["posted"], len(received))
        self.assertGreater(results["inflight_full"], 0)
        self.assertEqual(set(received), {("load-5", load["prefix"])})
        self.assertEqual(results["posted"], load["http_codes"]["200"])

    def test_filtered_log_excludes_sensitive_headers(self):
        row = {"RequestMethod": "POST", "RequestPath": "/orders", "request_X-Release-Lab-Stage": "load-5",
               "ServiceName": "orders-canary-8080", "request_Authorization": "private"}
        text = "ignored\n" + json.dumps(row) + "\n" + json.dumps({**row, "RequestPath": "/other"}) + "\n"
        saved = subprocess.check_output(["python3", str(HERE / "route-log.py")], text=True, input=text)
        self.assertNotIn("private", saved)
        self.assertEqual(json.loads(saved)["ServiceName"], "orders-canary-8080")

    def test_manifest(self):
        with tempfile.TemporaryDirectory() as classes:
            subprocess.run(["javac", "-d", classes, "OpenLoop.java", "OpenLoopTest.java"], cwd=HERE, check=True)
            subprocess.run(["java", "-ea", "-cp", classes, "OpenLoopTest"], check=True)
            raw = subprocess.check_output(["java", "-cp", classes, "OpenLoop", "--target",
                                           "http://127.0.0.1:1", "--rate", "10", "--seconds", "1"])
            load = json.loads(raw)
            self.assertEqual(10, traffic(load)["offered"])
            self.assertEqual(2, load["version"])
            self.assertGreater(traffic(load)["posted"], 0)
            load["windows"][0]["late"] += 1
            with self.assertRaises(ValueError):
                traffic(load)


if __name__ == "__main__":
    unittest.main()
