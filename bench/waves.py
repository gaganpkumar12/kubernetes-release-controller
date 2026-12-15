#!/usr/bin/env python3
"""Advance explicitly staged GitOps waves only after every prior cell is stable."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from enum import Enum
import json
import os
from pathlib import Path
import re
import subprocess
import time
from threading import Lock
from urllib.error import URLError
from urllib.request import Request, urlopen
import uuid


class Result(Enum):
    STABLE = "STABLE"
    ABORTED = "ABORTED"
    TIMED_OUT = "TIMED_OUT"


STOP = {"ABORT_REQUESTED", "RECOVERING", "ROLLED_BACK", "CONVERGED"}


def release_status(cell):
    endpoint = os.environ[cell["control_url_env"]].rstrip("/")
    url = f"{endpoint}/v1/releases/{cell['release_id']}"
    req = Request(url, headers={"Authorization": f"Bearer {os.environ[cell['token_env']]}"})
    with urlopen(req, timeout=4) as response:
        result = json.load(response)
    intent = result["intent"]
    if (intent["gitopsSha"], intent["cellId"]) != (cell["revision"], cell["cell"]):
        raise RuntimeError("Release ledger does not match the cell and commit in this wave")
    return result["status"]


def launch(cell):
    subprocess.run(["argocd", "--argocd-context", cell["argo_context"], "app", "sync", cell["app"],
                    "--revision", cell["revision"], "--async"], check=True)


def wait_cell(cell, timeout, emit):
    until = time.monotonic() + timeout
    last = None
    while time.monotonic() < until:
        try:
            state = release_status(cell)
        except (URLError, TimeoutError):
            state = "CONTROL_UNAVAILABLE"
        if state != last:
            emit(cell["cell"], state)
            last = state
        if state == "STABLE":
            return Result.STABLE
        if state in STOP:
            return Result.ABORTED
        time.sleep(3)
    return Result.TIMED_OUT


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("plan", type=Path)
    parser.add_argument("--evidence", type=Path, required=True)
    parser.add_argument("--timeout", type=int, default=1200)
    parser.add_argument("--sync", action="store_true", help="Request the planned GitOps syncs in the explicitly named contexts")
    args = parser.parse_args()
    waves = json.loads(args.plan.read_text())["waves"]
    cells = [cell for wave in waves for cell in wave]
    if not cells or len({cell["cell"] for cell in cells}) != len(cells):
        raise SystemExit("The wave plan needs unique named cells")
    for cell in cells:
        uuid.UUID(cell["release_id"])
        if not re.fullmatch(r"[0-9a-f]{40}", cell["revision"]):
            raise SystemExit("A wave must name an immutable GitOps commit")
        if args.sync and any(not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.:-]*", cell[k])
                             for k in ("app", "argo_context")):
            raise SystemExit("Invalid app or Argo context")
    if not args.sync:
        print(json.dumps({"mode": "plan", "waves": [[cell["cell"] for cell in wave] for wave in waves]}))
        return 0
    args.evidence.parent.mkdir(parents=True, exist_ok=True)
    lock = Lock()
    with args.evidence.open("x") as out:
        for number, wave in enumerate(waves, 1):
            def emit(cell, status):
                line = json.dumps({"wave": number, "cell": cell, "status": status,
                                   "time": datetime.now(timezone.utc).isoformat()})
                with lock:
                    print(line, file=out, flush=True)

            with ThreadPoolExecutor(max_workers=max(1, len(wave))) as pool:
                states = list(pool.map(release_status, wave))
                if any(state != "REQUESTED" for state in states):
                    for cell, state in zip(wave, states):
                        emit(cell["cell"], state)
                    emit(None, "FURTHER_WAVES_FROZEN")
                    return 1
                try:
                    list(pool.map(launch, wave))
                except subprocess.CalledProcessError:
                    emit(None, "SYNC_REQUEST_FAILED")
                    emit(None, "FURTHER_WAVES_FROZEN")
                    return 1
                for cell in wave:
                    emit(cell["cell"], "SYNC_REQUESTED")
                futures = [pool.submit(wait_cell, cell, args.timeout, emit) for cell in wave]
                results = [future.result() for future in futures]
            if any(result != Result.STABLE for result in results):
                emit(None, "FURTHER_WAVES_FROZEN")
                return 1
            emit(None, "WAVE_STABLE")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
