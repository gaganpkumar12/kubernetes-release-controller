#!/usr/bin/env python3
"""Check saved Kubernetes, Traefik and ledger evidence. No access to a cluster required."""
from datetime import datetime, timedelta
import json
from pathlib import Path
import re
import sys

STAGES = (5, 25, 100)
ROUTES = {"stage-5": 5, "stage-25-before-sync": 25, "stage-25-after-sync": 25,
          "stage-25-after-restart": 25, "stage-100": 100, "promoted": 0}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def stamp(s):
    # Traefik emits variable fractional precision. Python 3.9 accepts three or six digits.
    normalized = re.sub(r"\.(\d+)", lambda m: "." + m.group(1)[:6].ljust(6, "0"), s)
    return datetime.fromisoformat(normalized.replace("Z", "+00:00"))


def verify_window(detail, stage, baseline):
    w = detail["evidence"]
    start, end = stamp(w["start"]), stamp(w["end"])
    collected, now = stamp(w["collectedAt"]), stamp(detail["context"]["now"])
    require(end - start == timedelta(seconds=30) and end <= collected <= now <= end + timedelta(seconds=30),
            "stale or misaligned evidence")
    require(w["ready"] and w["observedWeight"] == stage and w["probeTelemetry"], "unverified stage")
    context = detail["context"]
    require(context["weight"] == stage and not context["benchmark"] and
            stamp(context["verifiedSince"]) <= start, "window precedes stage verification")
    stable, candidate = w["stable"], w["canary"]
    for cohort in (stable, candidate):
        require(cohort["attempts"] >= 500 and 0 <= cohort["p95Millis"] <= 250, "sample or latency gate")
        require(0 <= cohort["serverErrors"] / cohort["attempts"] < .005, "HTTP error gate")
        require(0 <= cohort["telemetryAgeSeconds"] <= 12, "stale HTTP series")
    require(candidate["p95Millis"] <= stable["p95Millis"] * 1.25, "relative latency gate")
    require(candidate["serverErrors"] / candidate["attempts"] -
            stable["serverErrors"] / stable["attempts"] <= .003, "relative error gate")
    if stage == 100:
        require(stable == baseline, "100% must use the passing 25% stable baseline")
    for key in ("canaryBusiness", "stableBusiness"):
        b = w[key]
        require(b["attempted"] >= 100 and b["unavailable"] == 0 and
                .99 <= b["completedByDeadline"] / b["attempted"] <= 1, "business gate")
    return {"end": w["end"], "samples": candidate["attempts"], "p95_ms": round(candidate["p95Millis"], 3),
            "on_time": w["canaryBusiness"]["completedByDeadline"], "attempts": w["canaryBusiness"]["attempted"]}


def verify(folder):
    def read(name):
        return json.loads((folder / (name + ".json")).read_text())

    intent = read("intent")
    release = read("promoted-release")
    audit = read("promoted-audit")
    roll = read("promoted-rollout")
    uid = roll["metadata"]["uid"]
    require(intent["policyVersion"] == "standard-v1" and intent["candidateDigest"] != intent["previousDigest"],
            "expected standard policy and a distinct candidate")
    require(release["intent"] == intent and not release["active"] and release["status"] == "STABLE",
            "release is not stable")
    require(roll["status"]["phase"] == "Healthy" and
            roll["status"]["stableRS"] == roll["status"]["currentPodHash"], "rollout not fully promoted")
    require([e["details"]["stage"] for e in audit if e["eventType"] == "PASS"] == list(STAGES),
            "wrong stage order")
    require(not any(e["eventType"] in ("FAIL", "CONTROLLER_ABORT", "ROLLED_BACK", "EMERGENCY_ABORT") for e in audit),
            "aborted release")
    require(audit[-1]["eventType"] == "STABLE", "missing stable event")
    final = audit[-1]["details"]
    require(final["rolloutUid"] == uid and final["stableDigest"] == intent["candidateDigest"]
            and final["gitopsSha"] == intent["gitopsSha"] and final["stableReady"] and final["healthy"]
            and final["stableTraffic"] and not final["aborted"], "incorrect stable revision")
    replay = read("stale-job-replay")
    require(replay["status"] == "WAIT" and "STALE_ANALYSIS_RUN" in replay["reasons"], "stale job accepted")
    for snapshot, weight in ROUTES.items():
        route, = [r for r in read(snapshot + "-routes") if r["name"] == "release-system-orders-traffic@kubernetescrd"]
        weights = {s["name"].split("-orders-")[1].split("-")[0]: s["weight"] for s in route["weighted"]["services"]}
        require(route["status"] == "enabled" and weights == {"stable": 100 - weight, "canary": weight},
                f"wrong route at {snapshot}")
    runs = {}
    for run in read("promoted-analysisruns")["items"]:
        args = {a["name"]: a.get("value") for a in run["spec"]["args"]}
        if args.get("release-id") == intent["releaseId"]:
            stage = int(args["stage"])
            require(stage not in runs and run["status"]["phase"] == "Successful", "unexpected analysis")
            require(args["application"] == intent["application"] and args["rollout-uid"] == uid
                    and args["candidate-hash"] == roll["status"]["stableRS"], "analysis revision mismatch")
            runs[stage] = run["metadata"]["uid"]
    require(set(runs) == set(STAGES) and len(set(runs.values())) == 3, "missing or reused AnalysisRun")
    baseline = None
    results = []
    for stage in STAGES:
        events = [e for e in audit if e["details"].get("stage") == stage and e["details"].get("decision")]
        last = events[-3:]
        require([e["eventType"] for e in last] == ["WAIT", "WAIT", "PASS"], "expected three windows")
        windows = []
        prior_end = None
        for index, event in enumerate(last, 1):
            d = event["details"]
            binding = d["binding"]
            require(d["policyVersion"] == "standard-v1" and d["decision"]["passStreak"] == index
                    and binding["runUid"] == runs[stage] and binding["rolloutUid"] == uid
                    and binding["candidateDigest"] == intent["candidateDigest"]
                    and binding["stableDigest"] == intent["previousDigest"], "wrong revision, run or streak")
            require(prior_end is None or prior_end == d["evidence"]["start"], "nonconsecutive evidence")
            prior_end = d["evidence"]["end"]
            windows.append(verify_window(d, stage, baseline))
        if stage == 25:
            baseline = last[-1]["details"]["evidence"]["stable"]
        results.append({"stage": stage, "run": runs[stage], "windows": windows})
    return {"release": intent["releaseId"], "status": "STABLE", "policy": intent["policyVersion"],
            "candidate": final["stableDigest"], "git": final["gitopsSha"], "stages": results}


if __name__ == "__main__":
    print(json.dumps(verify(Path(sys.argv[1])), indent=2))
