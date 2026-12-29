"""Recompute the incident timings from the recorded, ordered Linux probe samples."""
import json
from pathlib import Path
from statistics import median
import sys

if __package__:
    from .probe import CASES, check
else:
    from probe import CASES, check


def verify_route(row):
    case = row["case"]
    expected = CASES[case]
    facts = row["evidence"]
    check(facts["ready_during"] == (0 if case == "endpoints" else 1) and facts["ready_after"] == 1,
          "Unexpected ready endpoint count")
    if case in ("dns", "loss"):
        check(facts["rules_restored"] and sum(facts["drops"].values()) > 0, "Missing kernel drop or cleanup")
        if case == "dns":
            check(facts["service_ip_healthy"] and facts["drops"]["udp"] > 0, "Missing DNS isolation")
        else:
            check(facts["drops"]["tcp"] > 0, "No TCP packets dropped")
    if case in ("loss", "endpoints"):
        check(facts["dns_healthy"] and facts["direct_pod_healthy"], "Service failure not isolated")
    if case == "connections":
        check(facts["soft_limit"] == 16 and 0 < facts["connected_sockets"] < 16
              and facts["limit_restored"] and facts["other_process_healthy"], "Missing exhaustion evidence")

    inject, detected, repair, recovered = (row[name + "_us"] for name in ("injected", "detected", "repair", "recovered"))
    check(0 < inject <= detected <= repair <= recovered, "Out-of-order incident")
    previous, results = 0, {"baseline": [], "fault": [], "recovery": []}
    for sample in row["samples"]:
        start, end = sample["start_us"], sample["end_us"]
        check(previous <= start <= end, "Overlapping or invalid probe")
        previous = end
        phase = sample["phase"]
        low, high = {"baseline": (0, inject), "fault": (inject, detected), "recovery": (repair, recovered)}[phase]
        check(low <= start <= end <= high, "Probe outside phase")
        results[phase].append(sample["result"])
    check(results["baseline"][-3:] == ["ok"] * 3, "Missing healthy baseline")
    check(results["fault"][-2:] == [expected] * 2 and set(results["fault"]) <= {"ok", expected},
          "Unconfirmed fault")
    check(results["recovery"][-3:] == ["ok"] * 3, "Unconfirmed recovery")
    for phase, mark, limit, wanted in (("fault", detected, 2, expected), ("recovery", recovered, 3, "ok")):
        samples = [s for s in row["samples"] if s["phase"] == phase]
        check(samples[-1]["end_us"] == mark, "Timing does not match probe completion")
        check(all(results[phase][i:i+limit] != [wanted] * limit for i in range(len(samples) - limit)),
              "Confirmation was already reached")
    check(row["artifact_count"] == 1, "Expected exactly one fulfillment artifact")
    return {"detect_ms": (detected - inject) / 1000, "repair_to_healthy_ms": (recovered - repair) / 1000,
            "inject_to_healthy_ms": (recovered - inject) / 1000}


def verify_trial(row):
    times = verify_route(row)
    check(row["verified_us"] > row["recovered_us"] and row["order_status"] == "COMPLETED",
          "Missing business recovery")
    times["repair_to_verified_ms"] = (row["verified_us"] - row["repair_us"]) / 1000
    return times


def summarize(report):
    rows = report["trials"]
    check([r["case"] for r in rows] == list(CASES) * 3, "Expected three complete rounds")
    check(len({r["order"] for r in rows} | {report["baseline_order"]}) == len(rows) + 1, "Reused order ID")
    summary = {}
    for case in CASES:
        times = [verify_trial(row) for row in rows if row["case"] == case]
        summary[case] = {}
        for metric in times[0]:
            values = [t[metric] for t in times]
            summary[case][metric] = dict(median=median(values), minimum=min(values), maximum=max(values))
    return summary


if __name__ == "__main__":
    print(json.dumps(summarize(json.loads(Path(sys.argv[1]).read_text())), indent=2))
