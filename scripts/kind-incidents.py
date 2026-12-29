#!/usr/bin/env python3
"""Run bounded incidents in a private namespace on a local release-controller Kubernetes cluster."""
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import time
import tempfile
from datetime import datetime, timezone

ROOT = Path(__file__).resolve().parents[1]
NAME = os.getenv("KIND_NAME", "release-controller-lab")
STATE = Path(os.getenv("KIND_STATE", ROOT / ".kind" / NAME))
NS = "incident-" + secrets.token_hex(5)
NETWORK = sys.argv[1:] == ["--network"]
TAG = "compact" if NETWORK else "stable"
ORDERS = "release-controller/orders:" + TAG
PG = "postgres:18.2-alpine"
WORKER = "release-controller/fulfillment:" + TAG


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def command(*args):
    return ["kubectl", "--kubeconfig", str(STATE / "kubeconfig"), "--context", "kind-" + NAME, "-n", NS, *args]


def kube(*args, payload=None, check=True, timeout=45):
    return subprocess.run(command(*args),
                          input=json.dumps(payload) if payload else None, capture_output=True,
                          text=True, check=check, timeout=timeout)


def read(*args):
    return kube(*args).stdout.strip()


def shell(pod, script):
    return read("exec", pod, "--", "sh", "-ec", script)


def create(kind, name, spec):
    kube("create", "-f", "-", payload={"apiVersion": "v1", "kind": kind,
                                      "metadata": {"name": name, "labels": {"app": name}}, "spec": spec})


def pod(name, image, cpu="1", env=None, command=None, probe=None):
    container = {"name": name, "image": image, "imagePullPolicy": "Never",
                 "env": [{"name": k, "value": v} for k, v in (env or {}).items()],
                 "resources": {"requests": {"cpu": "50m", "memory": "48Mi"},
                               "limits": {"cpu": cpu, "memory": "384Mi"}}}
    if command:
        container["command"] = command
    if probe:
        container["readinessProbe"] = {**probe, "periodSeconds": 2, "timeoutSeconds": 3}
    spec = {"automountServiceAccountToken": False, "restartPolicy": "Never", "containers": [container]}
    if NETWORK and name == "client":
        container["securityContext"] = {"allowPrivilegeEscalation": False, "readOnlyRootFilesystem": True,
                                        "capabilities": {"drop": ["ALL"], "add": ["NET_ADMIN"]}}
        spec["activeDeadlineSeconds"] = 900
        spec["dnsConfig"] = {"options": [{"name": "attempts", "value": "1"}, {"name": "timeout", "value": "1"}]}
    create("Pod", name, spec)
    kube("wait", "--for=condition=Ready", "pod/" + name, "--timeout=150s", timeout=165)


def service(name, port):
    create("Service", name, {"selector": {"app": name}, "ports": [{"port": port, "targetPort": port}]})


def ready_endpoints():
    data = json.loads(read("get", "endpointslices", "-l", "kubernetes.io/service-name=orders", "-o", "json"))
    return sum(e["conditions"].get("ready") is True for item in data["items"] for e in (item.get("endpoints") or []))


def until(fn, expected):
    for _ in range(30):
        if fn() == expected:
            return
        time.sleep(0.5)
    raise RuntimeError(f"{fn.__name__} did not converge to {expected}")


def utc():
    return datetime.now(timezone.utc).isoformat()


def dns_revert():
    """Revert one client setting in a disposable repository, never the caller's checkout."""
    domain = f"{NS}.svc.cluster.local."
    correct = "orders." + domain
    typo = "typo." + domain
    with tempfile.TemporaryDirectory(prefix="incident-client-") as tmp:
        def git(*args):
            return subprocess.check_output(
                ["git", "-c", "user.name=Incident Lab", "-c", "user.email=lab@example.invalid",
                 "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null", *args],
                cwd=tmp, text=True).strip()

        config = Path(tmp) / "destination"
        git("init", "-q")
        for destination in (correct, typo):
            config.write_text(destination + "\n")
            git("add", "destination")
            git("commit", "-qm", "Set client destination to " + destination)
        broken = git("rev-parse", "HEAD")
        bad = kube("exec", "client", "--", "nslookup", config.read_text().strip(), check=False)
        require(bad.returncode and "NXDOMAIN" in bad.stdout + bad.stderr, "Expected NXDOMAIN")
        failed = utc()
        shell("client", f"nslookup {correct}")
        git("revert", "--no-edit", "HEAD")
        recovered = config.read_text().strip()
        require(recovered == correct, "Destination still incorrect after revert")
        shell("client", f"nslookup {recovered} && curl -fsS --max-time 5 "
              f"http://{recovered}:8080/actuator/health/readiness")
        return {"observed": "NXDOMAIN", "known_service_resolves": True, "first_failure_utc": failed,
                "fault_commit": broken, "revert_commit": git("rev-parse", "HEAD"),
                "route_restored_utc": utc(), "repository": "temporary client fixture"}


def verify_order(label):
    body = json.dumps({"order_id": label, "contract_version": 1, "items": [{"sku": "lab", "quantity": 1}]})
    result = shell("client", f"""curl -fsS --max-time 5 -H 'Content-Type: application/json' -d '{body}' http://orders:8080/orders
    echo
    for i in $(seq 1 40); do
      status=$(curl -fsS --max-time 4 http://orders:8080/orders/{label})
      if echo "$status" | grep -q COMPLETED; then echo "$status"; exit 0; fi
      sleep 0.25
    done
    exit 1""")
    # Independently check the durable effect after going through the same Service.
    n = read("exec", "db", "--", "psql", "-U", "postgres", "-Atc",
             f"select count(*) from fulfillment.artifact where order_id='{label}'")
    require(n == "1" and "ACCEPTED" in result, "Missing or duplicated fulfillment")
    if NETWORK:
        return {"order": label, "order_status": json.loads(result.splitlines()[-1])["status"],
                "artifact_count": int(n)}
    return label


def cpu_sample(limit):
    pod("cpu", ORDERS, cpu=limit, command=["sleep", "900"])
    try:
        raw = shell("cpu", """measure() {
          awk '/^nr_throttled |^throttled_usec / {print $2}' /sys/fs/cgroup/cpu.stat
          cut -d' ' -f1 /proc/uptime
        }
        measure
        dd if=/dev/zero bs=1048576 count=32 2>/dev/null | gzip -1 >/dev/null
        measure""")
        a, b, t, c, d, u = map(float, raw.split())
        return {"limit": limit, "throttled_periods": int(c - a), "throttled_us": int(d - b),
                "elapsed_s": round(u - t, 3)}
    finally:
        kube("delete", "pod/cpu", "--grace-period=1")


def selector(old, new):
    # Compare and swap only this namespace's disposable Service selector.
    path = "/spec/selector/app"
    patch = [{"op": "test", "path": path, "value": old}, {"op": "replace", "path": path, "value": new}]
    kube("patch", "service/orders", "--type=json", "-p", json.dumps(patch), timeout=12)


def network_trial(case, addresses, number, monitor):
    args = command("--request-timeout=80s", "exec", "-i", "client", "--",
                   "python", "-u", "/probe.py", case, *addresses)
    alerts = {}
    detached = False
    during = result = order = None
    with subprocess.Popen(args, text=True, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as child:
        try:
            for line in child.stdout:
                event = json.loads(line)
                action = event.get("action")
                if action == "detach" and case == "endpoints":
                    selector("orders", "none")
                    detached = True
                elif action == "restore" and detached:
                    selector("none", "orders")
                    detached = False
                elif action == "diagnose":
                    until(ready_endpoints, 0 if detached else 1)
                    during = ready_endpoints()
                    if case == "connections":
                        shell("client", "curl -fsS --max-time 3 http://orders:8080/actuator/health/readiness")
                    if monitor:
                        monitor.detected(case)
                        alerts["firing_observed_utc"] = utc()
                    child.stdin.write("ok\n")
                    child.stdin.flush()
                elif action == "verify":
                    until(ready_endpoints, 1)
                    order = verify_order(f"{NS}-{case}-{number}")
                    child.stdin.write("ok\n")
                    child.stdin.flush()
                else:
                    require(event.get("case") == case and result is None, "Unexpected probe output")
                    result = event
            require(child.wait(timeout=5) == 0 and result and order and during is not None, "Incomplete incident")
        finally:
            if child.poll() is None:
                child.terminate()
            if detached:
                selector("none", "orders")
    result["evidence"].update(ready_during=during, ready_after=1)
    if case == "connections":
        result["evidence"]["other_process_healthy"] = True
    result.update(order)
    result["verified_utc"] = utc()
    if monitor:
        monitor.verified(result)
        alerts["resolved_observed_utc"] = utc()
        result["prometheus"] = alerts
    return result


def network_exercise():
    from network.probe import CASES, INTERVAL, TIMEOUT
    from network.report import summarize
    service_ip = read("get", "service/orders", "-o", "jsonpath={.spec.clusterIP}")
    pod_ip = read("get", "pod/orders", "-o", "jsonpath={.status.podIP}")
    dns = shell("client", "awk '/^nameserver / {print $2;exit}' /etc/resolv.conf")
    host = f"orders.{NS}.svc.cluster.local."
    require(dns == read("get", "service/kube-dns", "--namespace=kube-system", "-o", "jsonpath={.spec.clusterIP}"),
            "Expected dedicated cluster DNS")
    report = {"scope": "single-node Kubernetes, isolated Linux client pod, synthetic orders",
              "engine": os.environ["NETWORK_ENGINE"],
              "kubernetes": read("get", "node", NAME + "-control-plane", "-o", "jsonpath={.status.nodeInfo.kubeletVersion}"),
              "started_utc": utc(), "kernel": shell("client", "uname -r"),
              "filter": shell("client", "iptables --version"),
              "probe_interval_ms": int(INTERVAL * 1000), "socket_timeout_ms": int(TIMEOUT * 1000),
              "baseline_order": verify_order("baseline")["order"], "trials": []}
    monitor = None
    if os.getenv("NETWORK_ALERTS") == "true":
        from network.monitor import Monitor
        monitor = Monitor(kube, shell)
    for repeat in range(1, 4):
        for case in CASES:
            result = network_trial(case, (service_ip, pod_ip, dns, host), repeat, monitor)
            report["trials"].append(result)
            print(repeat, case, "detection ms", (result["detected_us"] - result["injected_us"]) / 1000,
                  "recovery ms", (result["recovered_us"] - result["repair_us"]) / 1000, flush=True)
    report["summary"] = summarize(report)
    return report


def run():
    password = secrets.token_hex(20)
    service("db", 5432)
    pod("db", PG, env={"POSTGRES_PASSWORD": password},
        probe={"exec": {"command": ["pg_isready", "-h", "127.0.0.1", "-U", "postgres"]}})
    env = {"SPRING_DATASOURCE_URL": "jdbc:postgresql://db:5432/postgres",
           "SPRING_DATASOURCE_USERNAME": "postgres", "SPRING_DATASOURCE_PASSWORD": password,
           "JAVA_TOOL_OPTIONS": "-XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1 -Xmx160m",
           "RELEASE_ENVIRONMENT": "kind", "DB_POOL_SIZE": "3"}
    probe = {"httpGet": {"path": "/actuator/health/readiness", "port": 8080}}
    service("orders", 8080)
    pod("orders", ORDERS, env=env, probe=probe)
    pod("worker", WORKER, env=env, probe=probe)
    if NETWORK:
        pod("client", "release-controller/network-probe:local", command=["sleep", "900"],
            env={"NETWORK_LAB": "isolated-client"})
    else:
        pod("client", ORDERS, command=["sleep", "1200"])
    until(ready_endpoints, 1)
    if NETWORK:
        return network_exercise()
    report = {"scope": "isolated kind namespace, synthetic orders", "baseline": verify_order("baseline")}

    def record(name, start, **facts):
        facts["recovery_order"] = verify_order(name)
        facts["effect_verified_utc"] = utc()
        facts["drill_seconds_including_checks"] = round(time.monotonic() - start, 2)
        report[name] = facts
        print(name, facts, flush=True)

    start = time.monotonic()
    record("dns", start, **dns_revert())

    ip = read("get", "pod/orders", "-o", "jsonpath={.status.podIP}")
    require(re.fullmatch(r"[0-9.]+", ip), "This fixture expects an IPv4 kind network")
    health = "curl -fsS --max-time 3 http://orders:8080/actuator/health/readiness"
    for label, patch, expected, restore in [
        ("selector", {"selector": {"app": "misspelled"}}, 0, {"selector": {"app": "orders"}}),
        ("port", {"ports": [{"port": 8080, "targetPort": 8099}]}, 1,
         {"ports": [{"port": 8080, "targetPort": 8080}]})
    ]:
        start = time.monotonic()
        def change(spec):
            kube("patch", "service/orders", "--type=merge", "-p", json.dumps({"spec": spec}))
        change(patch)
        until(ready_endpoints, expected)
        def reachable():
            return kube("exec", "client", "--", "sh", "-ec", health, check=False).returncode == 0
        until(reachable, False)
        failed = utc()
        shell("client", health.replace("orders:8080", ip + ":8080"))
        shell("orders", "netstat -lnt | grep ':8080 .*LISTEN'")
        change(restore)
        until(ready_endpoints, 1)
        until(reachable, True)
        record(label, start, ready_endpoints_during_fault=expected, direct_pod_healthy=True,
               listening_port=8080, service_failed=True, first_failure_utc=failed, route_restored_utc=utc())

    start = time.monotonic()
    samples = [cpu_sample(limit) for limit in ("1", "100m", "1")]
    require(samples[1]["throttled_periods"] > 0 and samples[1]["elapsed_s"] > samples[2]["elapsed_s"],
            f"No measurable throttling and recovery: {samples}")
    record("cpu", start, compression_32_mib=samples,
           linux_pressure=shell("client", "cat /proc/pressure/cpu /proc/pressure/io").splitlines())
    start = time.monotonic()
    # Hold an exclusive lock only inside the disposable pod. Automatic rollback bounds the fault.
    def sql(statement):
        return read("exec", "db", "--", "psql", "-U", "postgres", "-v", "ON_ERROR_STOP=1", "-Atc", statement)

    with ThreadPoolExecutor(max_workers=2) as pool:
        lock = pool.submit(sql, "begin; lock orders.orders in access exclusive mode; select pg_sleep(12); rollback")
        until(lambda: sql("select count(*) from pg_locks where relation='orders.orders'::regclass "
                          "and mode='AccessExclusiveLock' and granted"), "1")
        clients = pool.submit(shell, "client", """
          for i in 1 2 3 4 5 6; do
            curl -fsS --max-time 25 http://orders:8080/orders/baseline &
          done
          wait""")
        waiting = 0
        pending = 0
        for _ in range(10):
            waiting = int(sql("select count(*) from pg_stat_activity where wait_event_type='Lock'"))
            gauges = shell("client", "curl -fsS --max-time 5 http://orders:8080/actuator/prometheus")
            pending = max([float(line.split()[-1]) for line in gauges.splitlines()
                           if line.startswith("hikaricp_connections_pending{")] or [0])
            if pending >= 1 and waiting >= 1:
                break
        lock.result()
        require(clients.result().count("COMPLETED") == 6, "Blocked reads did not all recover")
    require(waiting and pending, f"Could not confirm lock and pool pressure: {waiting}, {pending}")
    record("pool", start, postgres_lock_waiters=waiting, hikari_pending=pending, recovered_reads=6)

    return report


def main():
    require(not sys.argv[1:] or NETWORK, "Usage: kind-incidents.py [--network]")
    if NETWORK:
        require(re.fullmatch("release-controller-compact-net-[0-9a-f]{8}", NAME), "Expected a private network lab")
        require(STATE == ROOT / ".kind" / NAME, "Unexpected network lab directory")
    require(re.fullmatch("release-controller-[a-z0-9-]+", NAME), "Use a release-controller kind cluster")
    require((STATE / "kubeconfig").is_file(), "Create the local kind lab first")
    server = read("config", "view", "--minify", "-o", "jsonpath={.clusters[0].cluster.server}")
    require(re.fullmatch(r"https://127\.0\.0\.1:[0-9]+", server), "Expected a loopback API server")
    require(read("get", "node/" + NAME + "-control-plane", "-o", "name") == "node/" + NAME + "-control-plane",
            "Expected the named kind control plane")
    kube("create", "namespace", NS)
    print("Disposable namespace:", NS, flush=True)
    try:
        report = run()
        report["finished_utc"] = utc()
        out = STATE / "evidence" / (NS + ".json")
        out.parent.mkdir(exist_ok=True)
        out.write_text(json.dumps(report, indent=2) + "\n")
        print(out)
        if NETWORK and os.getenv("NETWORK_ALERTS") == "true":
            from network.timeline import timeline
            out.with_suffix(".md").write_text(timeline(report) + "\n")
            print(out.with_suffix(".md"))
    except subprocess.CalledProcessError as exc:
        if os.getenv("NETWORK_ALERTS") == "true":
            print(kube("logs","monitor","-c","prometheus","--tail=8",check=False).stdout,flush=True)
        print(exc.stderr, flush=True)
        print(read("get", "pods", "-o", "wide"), flush=True)
        raise
    finally:
        kube("delete", "namespace", NS, "--wait=false")


if __name__ == "__main__":
    main()
