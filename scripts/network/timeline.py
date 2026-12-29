"""Rebuild the monitored incident timeline. Linux durations and host UTC remain separate."""
from datetime import datetime
import json
from pathlib import Path
import sys

from .probe import check
from .report import summarize, verify_trial


def timeline(report):
    check(summarize(report) == report["summary"], "Timing summary drift")
    lines = ["# Network drill · verified recovery", "",
             "Each row required two failed probes, a firing Prometheus alert, three healthy probes, "
             "a completed order and one fulfillment record before the alert cleared.", "",
             "Times of day are UTC on the observer. Durations are milliseconds on the Linux client. "
             "Detection starts at injection. Route and order durations start at repair.", "",
             "| Trial | Fault | Detect ms | Alert firing | Route ms | Order ms | Order verified | Alert clear |",
             "|---:|---|---:|---|---:|---:|---|---|"]
    previous = datetime.fromisoformat(report["started_utc"])
    for n, row in enumerate(report["trials"], 1):
        proof = row.get("prometheus", {})
        check(all(k in proof for k in ("firing_observed_utc", "resolved_observed_utc")), "Missing alert observation")
        fired, verified, clear = [datetime.fromisoformat(s) for s in (
            proof["firing_observed_utc"], row["verified_utc"], proof["resolved_observed_utc"])]
        check(previous <= fired < verified < clear, "Invalid alert chronology")
        previous = clear
        t = verify_trial(row)
        lines.append(f"| {n} | {row['case']} | {t['detect_ms']:.1f} | {fired:%H:%M:%S.%f} | "
                     f"{t['repair_to_healthy_ms']:.1f} | {t['repair_to_verified_ms']:.1f} | "
                     f"{verified:%H:%M:%S.%f} | {clear:%H:%M:%S.%f} |")
    check(previous <= datetime.fromisoformat(report["finished_utc"]), "Incomplete observation window")
    return "\n".join(lines)


if __name__ == "__main__":
    print(timeline(json.loads(Path(sys.argv[1]).read_text())))
