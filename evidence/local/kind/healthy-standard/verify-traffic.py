"""Reconcile the offered, dispatched, and observed traffic in each saved run."""
from collections import Counter
import gzip
import json
from pathlib import Path


root = Path(__file__).resolve().parent
attempts = {
    "kind-attempt": ("initial-load-5.json", "load-5.json"),
    "k3s-attempt": ("java-load-5.json", "load-5.json"),
    "vm-database-attempt": ("load-5.json",),
}
summary = []

for attempt, driver_files in attempts.items():
    path = root / attempt

    def read(name):
        return json.loads((path / name).read_text())

    intent = read("intent.json")
    release = read("held-release.json")
    assert intent["policyVersion"] == "standard-v1"
    assert release["intent"]["releaseId"] == intent["releaseId"]
    assert release["status"] == "WAITING_FOR_SAMPLES"
    assert release["active"]

    route = next(service for service in read("stage-5-routes.json")
                 if service["name"] == "release-system-orders-traffic@kubernetescrd")
    weights = {service["name"].split("orders-")[1].split("-")[0]: service["weight"]
               for service in route["weighted"]["services"]}
    assert route["status"] == "enabled" and weights == {"stable": 95, "canary": 5}

    offered = sent = dropped = 0
    client_codes = Counter()
    for filename in driver_files:
        driver = read(filename)
        offered += driver["offered"]
        dropped += driver["dropped_before_dispatch"]
        sent += sum(cell["posted"] for cell in driver["cells"])
        client_codes.update(driver["http_codes"])
    assert offered == sent + dropped
    assert sent == sum(client_codes.values())

    router_codes = Counter()
    router_services = Counter()
    with gzip.open(path / "stage-5-traefik.jsonl.gz", "rt") as requests:
        for line in requests:
            entry = json.loads(line)
            assert entry["RequestMethod"] == "POST" and entry["RequestPath"] == "/orders"
            assert entry["request_X-Release-Lab-Stage"] == "load-5"
            router_codes[str(entry["DownstreamStatus"])] += 1
            router_services[entry["ServiceName"]] += 1
    observed = sum(router_codes.values())
    router = read("router-observed.json")["load-5"]
    assert 0 < observed <= sent and observed == router["observed"]
    assert router_codes == router["statuses"] and router_services == router["services"]

    audit = read("held-audit.json")
    assert all(event["eventType"] not in {"PASS", "STABLE"} for event in audit)
    assert {event["details"]["weight"] for event in audit if event["eventType"] == "STAGE_STARTED"} == {5}
    windows = [
        event["details"]["evidence"]["canary"]["attempts"]
        for event in audit
        if event["eventType"] == "WAIT" and event["details"].get("stage") == 5
        and event["details"].get("evidence", {}).get("canary")
    ]
    assert windows and max(windows) < 500
    summary.append({
        "attempt": attempt,
        "releaseId": intent["releaseId"],
        "policyVersion": intent["policyVersion"],
        "stage": 5,
        "statusAtCapture": release["status"],
        "offered": offered,
        "sent": sent,
        "routerObserved": observed,
        "routerObservedByService": dict(router_services),
        "candidateHttpSamplesInRecordedWindows": windows,
        "candidateHttpMinimumPerWindow": 500,
    })

print(json.dumps(summary, indent=2))
