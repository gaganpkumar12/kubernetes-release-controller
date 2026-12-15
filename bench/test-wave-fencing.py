#!/usr/bin/env python3
"""Exercise the wave driver against loopback ledger fixtures and a recording Argo CLI."""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
from threading import Thread
import uuid

runner = Path(__file__).resolve().with_name("waves.py")
plan = {"waves": [[], []]}
by_id = {}

revision = "a" * 40
for name, wave in (("canary-a", 0), ("canary-b", 0), ("next-c", 1)):
    release_id = str(uuid.uuid4())
    cell = {"cell": name, "app": name, "argo_context": "test-kube",
            "revision": revision, "release_id": release_id,
            "control_url_env": "WAVE_TEST_URL", "token_env": "WAVE_TEST_TOKEN"}
    plan["waves"][wave].append(cell)
    by_id[release_id] = name

def test(path, failure):
    trace = path / "sync"
    cli = path / "argocd"
    cli.write_text("#!/bin/sh\nprintf '%s\\n' \"$5\" >> \"$WAVE_TRACE\"\n")
    cli.chmod(0o755)

    class TestAPI(BaseHTTPRequestHandler):
        def do_GET(self):
            cell = by_id.get(self.path.rsplit("/", 1)[-1])
            if cell is None or self.headers.get("Authorization") != "Bearer fixture":
                self.send_error(404 if cell is None else 401)
                return
            launched = trace.exists() and cell in trace.read_text().splitlines()
            status = "REQUESTED"
            if launched:
                status = "ABORT_REQUESTED" if failure and cell == "canary-b" else "STABLE"
            result = json.dumps({"intent": {"gitopsSha": revision, "cellId": cell}, "status": status})
            self.send_response(200)
            self.end_headers()
            self.wfile.write(result.encode())

        def log_message(self, *args):
            pass

    with ThreadingHTTPServer(("127.0.0.1", 0), TestAPI) as server:
        Thread(target=server.serve_forever, daemon=True).start()
        plan_file = path / "plan.json"
        evidence = path / "wave-evidence.jsonl"
        plan_file.write_text(json.dumps(plan))
        env = dict(os.environ, WAVE_TRACE=str(trace), WAVE_TEST_TOKEN="fixture",
                   WAVE_TEST_URL=f"http://127.0.0.1:{server.server_port}")
        env["PATH"] = f"{path}:{env['PATH']}"
        run = subprocess.run([sys.executable, str(runner), str(plan_file), "--sync",
                              "--timeout", "10", "--evidence", str(evidence)], env=env)
        server.shutdown()
    calls = trace.read_text().splitlines()
    events = [json.loads(line) for line in evidence.read_text().splitlines()]
    assert sorted(calls) == (["canary-a", "canary-b"] if failure else ["canary-a", "canary-b", "next-c"]), (calls, events)
    assert run.returncode == (1 if failure else 0)
    assert events[-1]["status"] == ("FURTHER_WAVES_FROZEN" if failure else "WAVE_STABLE")
    return {"scenario": "one_cell_aborts" if failure else "all_cells_stable", "exit": run.returncode,
            "requested_syncs": calls, "events": events}

if __name__ == "__main__":
    with TemporaryDirectory() as temp:
        samples = []
        for index, failure in enumerate((True, False)):
            path = Path(temp) / str(index)
            path.mkdir()
            samples.append(test(path, failure))
        print(json.dumps(samples, indent=2))
