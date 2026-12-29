#!/usr/bin/env python3
"""Start an isolated PostgreSQL instance and exercise the packaged services over HTTP."""

import argparse
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen
import uuid

ROOT = Path(__file__).resolve().parents[1]
FIXTURES = ROOT / "fixtures" / "data"
JAR_VERSION = "0.1.0-SNAPSHOT"
JAVA = ["java", "-XX:ActiveProcessorCount=2", "-XX:TieredStopAtLevel=1", "-Xmx256m"]
PROBE_AUTH = {"X-Probe-Token": "local-integration-probe"}
REPAIR_AUTH = {"X-Repair-Token": "local-integration-repair"}


def free_port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def postgres_bin(command):
    if os.environ.get("PG_BIN"):
        return str(Path(os.environ["PG_BIN"]) / command)
    found = shutil.which(command)
    if found:
        return found
    pg_config = shutil.which("pg_config")
    if pg_config:
        path = Path(subprocess.check_output([pg_config, "--bindir"], text=True).strip()) / command
        if path.is_file():
            return str(path)
    raise RuntimeError(f"{command} is required. Set PG_BIN to the PostgreSQL installation bin directory.")


def request(port, path, expected=200, payload=None, headers=None, timeout=15):
    headers = dict(headers or {})
    body = None
    if payload is not None:
        body = json.dumps(payload).encode()
        headers["Content-Type"] = "application/json"
    try:
        response = urlopen(Request(f"http://127.0.0.1:{port}{path}", body, headers), timeout=timeout)
    except HTTPError as failure:
        response = failure
    with response:
        data = response.read().decode()
        assert response.code == expected, f"{path} expected HTTP {expected}, got {response.code}: {data}"
        return json.loads(data) if "json" in response.headers.get("Content-Type", "") else data


def run(*args, **kwargs):
    return subprocess.run(args, cwd=ROOT, check=True, text=True, **kwargs)


def fixture(name, order_id, quantity=None):
    command = json.loads((FIXTURES / f"order-{name}.json").read_text())
    command["order_id"] = order_id
    if quantity is not None:
        command["items"][0]["quantity"] = quantity
    return command


class Scenario:
    def __init__(self, scratch):
        self.scratch = Path(scratch)
        self.startup_timeout = int(os.environ.get("DATA_STARTUP_TIMEOUT_S", "120"))
        if self.startup_timeout < 1:
            raise ValueError("DATA_STARTUP_TIMEOUT_S must be a positive number of seconds")
        self.db_port = free_port()
        self.order_port = free_port()
        self.second_order_port = free_port()
        self.worker_port = free_port()
        self.wrong_worker_port = free_port()
        self.children = {}
        self.pg = self.scratch / "pg"
        self.env = {
            **os.environ,
            "SPRING_DATASOURCE_URL": f"jdbc:postgresql://127.0.0.1:{self.db_port}/orders",
            "SPRING_DATASOURCE_USERNAME": "postgres",
            "SPRING_DATASOURCE_PASSWORD": "",
            "PROBE_TOKEN": PROBE_AUTH["X-Probe-Token"],
            "REPAIR_TOKEN": REPAIR_AUTH["X-Repair-Token"],
            "CELL_ID": "integration",
            "RELEASE_ENVIRONMENT": "local",
            "WORKER_POLL_MS": "50",
            "WORKER_PROBE_POLL_MS": "50",
            "DB_INTEGRATION_TEST": "true",
        }

    def start_database(self):
        run(postgres_bin("initdb"), "-D", str(self.pg), "-U", "postgres",
            "--auth=trust", "--no-locale", "--encoding=UTF8", stdout=subprocess.DEVNULL)
        run(postgres_bin("pg_ctl"), "-D", str(self.pg), "-l", str(self.scratch / "postgres.log"),
            "-o", f"-p {self.db_port} -h 127.0.0.1 -k {self.scratch}", "-w", "start",
            stdout=subprocess.DEVNULL)
        run(postgres_bin("createdb"), "-h", "127.0.0.1", "-p", str(self.db_port), "-U", "postgres", "orders")

    def close(self):
        for label in list(self.children):
            self.stop(label)
        if (self.pg / "postmaster.pid").exists():
            run(postgres_bin("pg_ctl"), "-D", str(self.pg), "-w", "-m", "fast", "stop",
                stdout=subprocess.DEVNULL)

    def logs(self):
        for path in sorted(self.scratch.glob("*.log")):
            print(f"\n{path.name}\n{path.read_text(errors='replace')[-5000:]}", flush=True)

    def psql(self, *args, env=None):
        return run(postgres_bin("psql"), "-h", "127.0.0.1", "-p", str(self.db_port),
                   "-U", "postgres", "-d", "orders", "-XAt", "-v", "ON_ERROR_STOP=1",
                   *args, env=env, capture_output=True).stdout.strip()

    def start(self, label, service, port, revision, compatibility="expanded", **settings):
        self.stop(label)
        args = [*JAVA, "-jar", str(self.scratch / f"{service}.jar"), f"--server.port={port}"]
        with (self.scratch / f"{label}-{revision}.log").open("w") as output:
            process = subprocess.Popen(args, cwd=ROOT, env={**self.env, **settings,
                                       "APP_REVISION": revision, "SCHEMA_COMPAT": compatibility},
                                       stdout=output, stderr=subprocess.STDOUT)
        self.children[label] = process
        deadline = time.monotonic() + self.startup_timeout
        while time.monotonic() < deadline and process.poll() is None:
            try:
                if request(port, "/actuator/health/readiness", timeout=5)["status"] == "UP":
                    return
            except (AssertionError, URLError, TimeoutError, socket.timeout, ConnectionResetError):
                time.sleep(0.1)
        raise AssertionError(f"{label} readiness failed after {self.startup_timeout}s (exit={process.poll()})")

    def stop(self, label):
        process = self.children.pop(label, None)
        if process is not None and process.poll() is None:
            process.terminate()
            try:
                process.wait(10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()

    def migrate(self, expected):
        result = subprocess.run([*JAVA, "-jar", str(self.scratch / "orders.jar"),
                                 "--spring.profiles.active=migrate"],
                                cwd=ROOT, env=self.env, text=True, stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT, timeout=self.startup_timeout)
        (self.scratch / f"migration-{expected}.log").write_text(result.stdout)
        assert (result.returncode == 0) == expected, result.stdout
        if not expected:
            assert "lock timeout" in result.stdout, result.stdout

    def effect(self, order_id):
        return json.loads(self.psql("-v", f"order_id={order_id}", "-f", str(FIXTURES / "effect.sql")))

    def wait_effect(self, order_id, revision, deadline_seconds=15):
        deadline = time.monotonic() + deadline_seconds
        while time.monotonic() < deadline:
            effect = self.effect(order_id)
            if effect["effects"]:
                assert effect["orders"] == effect["work"] == effect["effects"] == 1, effect
                assert effect["worker_revision"] == revision, effect
                return effect
            time.sleep(0.1)
        raise AssertionError(f"No effect in {deadline_seconds}s for {order_id}")

    def submit(self, order_id, version="v1", quantity=None, expected=200):
        return request(self.order_port, "/orders", expected, fixture(version, order_id, quantity))


def build(scratch, needs_fault, needs_legacy):
    run("mvn", "-B", "-ntp", "-pl", "services/orders,services/fulfillment", "-am", "package", "-DskipTests")
    for module in ("orders", "fulfillment"):
        shutil.copy2(ROOT / "services" / module / "target" / f"{module}-{JAR_VERSION}.jar",
                     scratch / f"{module}.jar")
    if needs_fault:
        run("mvn", "-B", "-ntp", "-pl", "services/orders", "-am", "-P", "sandbox-fault", "package", "-DskipTests")
        shutil.copy2(ROOT / "services/orders/target/sandbox-fault" / f"orders-{JAR_VERSION}.jar",
                     scratch / "bad.jar")
    if needs_legacy:
        run("mvn", "-B", "-ntp", "-pl", "services/orders,services/fulfillment", "-am",
            "-P", "legacy-schema", "package", "-DskipTests")
        for module in ("orders", "fulfillment"):
            shutil.copy2(ROOT / "services" / module / "target" / "legacy-schema" / f"{module}-{JAR_VERSION}.jar",
                         scratch / f"{module}-legacy.jar")


def stable_demo(test):
    test.start("orders", "orders", test.order_port, "good-orders")
    test.start("worker", "fulfillment", test.worker_port, "good-worker")
    order_id = "stable-tiny"
    ack = test.submit(order_id)
    assert ack == test.submit(order_id), "A repeated request changed its acknowledgement"
    assert ack["status"] == "ACCEPTED"
    test.submit(order_id, quantity=3, expected=409)
    effect = test.wait_effect(order_id, "good-worker")
    status = request(test.order_port, f"/orders/{order_id}")
    assert status["status"] == "COMPLETED"
    assert status["acceptance_revision"] == "good-orders" and status["worker_revision"] == "good-worker"
    assert status["accepted_at"] == ack["accepted_at"] and status["completed_at"]
    print(json.dumps({"scenario": "stable", "http_status": 200, "ack": ack, "effect": effect}))


def fault_demo(test):
    denied = subprocess.run([*JAVA, "-jar", str(test.scratch / "bad.jar")], cwd=ROOT,
                            env={**test.env, "RELEASE_ENVIRONMENT": "production"}, text=True,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=test.startup_timeout)
    assert denied.returncode != 0 and "disabled in production" in denied.stdout, denied.stdout
    if "orders" not in test.children:
        test.start("orders", "orders", test.order_port, "good-orders")
    if "worker" not in test.children:
        test.start("worker", "fulfillment", test.worker_port, "good-worker")
    test.start("fault-orders", "bad", test.second_order_port, "bad-orders")
    order_id = "sandbox-tiny"
    command = fixture("v1", order_id)
    started = time.monotonic()
    ack = request(test.second_order_port, "/orders", payload=command)
    assert ack == request(test.second_order_port, "/orders", payload=command) and ack["status"] == "ACCEPTED"
    assert set(ack) == {"order_id", "status", "accepted_at"}
    time.sleep(max(0, 15 - (time.monotonic() - started)))
    effect = test.effect(order_id)
    assert effect["orders"] == 1 and effect["work"] == effect["effects"] == 0, effect
    assert request(test.second_order_port, f"/orders/{order_id}")["status"] == "ACCEPTED"
    print(json.dumps({"scenario": "semantic_failure", "http_status": 200, "ack": ack, "effect": effect,
                      "completion_deadline_seconds": 15}), flush=True)
    test.stop("fault-orders")
    assert test.submit(order_id) == ack and test.effect(order_id)["work"] == 0
    repair = {"repair_id": str(uuid.uuid4()), "reason": "Replace missing work following sandbox rollback"}
    path = f"/internal/repairs/orders/{order_id}"
    request(test.order_port, path, 401, repair)
    result = request(test.order_port, path, payload=repair, headers=REPAIR_AUTH)
    assert result == request(test.order_port, path, payload=repair, headers=REPAIR_AUTH)
    request(test.order_port, path, 409, {**repair, "repair_id": str(uuid.uuid4())}, REPAIR_AUTH)
    effect = test.wait_effect(order_id, "good-worker")
    assert test.psql("-c", """
        SELECT count(*) FROM orders.repair_event r
            JOIN fulfillment.artifact a ON a.work_id = r.new_work_id
            WHERE r.original_effect = 'WORK_AND_ARTIFACT_MISSING'
        """) == "1"
    print(json.dumps({"scenario": "idempotent_repair", "repair": result, "effect": effect}))


def reject_locked_expand(test):
    env = {**os.environ, "PGAPPNAME": "fixture-hold-schema-lock"}
    with (test.scratch / "held-migration-lock.log").open("w") as output:
        lock = subprocess.Popen([postgres_bin("psql"), "-h", "127.0.0.1", "-p", str(test.db_port),
                                 "-U", "postgres", "-d", "orders", "-X", "-v", "ON_ERROR_STOP=1",
                                 "-c", "BEGIN; LOCK TABLE orders.orders IN ACCESS EXCLUSIVE MODE; SELECT pg_sleep(180)"],
                                cwd=ROOT, env=env, stdout=output, stderr=subprocess.STDOUT)
    try:
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            held = test.psql("-c", """
                    SELECT count(*) FROM pg_locks l JOIN pg_stat_activity a USING (pid)
                    WHERE a.application_name = 'fixture-hold-schema-lock'
                      AND l.relation = 'orders.orders'::regclass AND l.granted
                    """)
            if held == "1":
                break
            time.sleep(0.05)
        else:
            raise AssertionError("Cannot establish migration lock fixture")
        test.migrate(expected=False)
    finally:
        test.psql("-c", "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE application_name = 'fixture-hold-schema-lock'")
        lock.wait(timeout=5)
    assert test.psql("-c", """
        SELECT count(*) FROM information_schema.columns
        WHERE table_schema = 'orders' AND table_name = 'orders' AND column_name = 'shipping_method'
        """) == "0"
    assert test.effect("pending-before-expand")["work"] == 1


def compatibility(test):
    test.start("legacy-orders", "orders-legacy", test.order_port, "legacy-orders")
    old_ack = test.submit("pending-before-expand")
    assert test.effect("pending-before-expand")["work"] == 1
    reject_locked_expand(test)
    test.migrate(expected=True)
    test.start("expanded-orders", "orders", test.second_order_port, "expanded-orders",
               SPRING_FLYWAY_ENABLED="false")

    # Keep the deployed V1 writer running and route to it after fresh V2 writes.
    # Queue both versions before bringing each selected worker online.
    for worker in ("legacy", "expanded"):
        legacy_order = f"matrix-legacy-{worker}"
        expanded_order = f"matrix-expanded-{worker}"
        test.submit(legacy_order)
        ack = request(test.second_order_port, "/orders", payload=fixture("v2", expanded_order))
        assert test.submit(expanded_order, "v2") == ack
        assert request(test.order_port, f"/orders/{expanded_order}")["status"] == "ACCEPTED"

        result_revision = worker + "-worker"
        artifact = "fulfillment-legacy" if worker == "legacy" else "fulfillment"
        test.start("worker", artifact, test.worker_port, result_revision)
        for writer, order_id in (("legacy", legacy_order), ("expanded", expanded_order)):
            effect = test.wait_effect(order_id, result_revision)
            assert request(test.order_port, f"/orders/{order_id}")["status"] == "COMPLETED"
            print(json.dumps({"scenario": "compatibility", "writer": writer, "worker": worker,
                              "effect": effect}), flush=True)
        if worker == "legacy":
            test.wait_effect("pending-before-expand", result_revision)
            assert test.submit("pending-before-expand") == old_ack
        test.stop("worker")

    test.psql("-v", "batch=100", "-f", "scripts/data-backfill.sql")
    repeat = test.psql("-v", "batch=100", "-f", "scripts/data-backfill.sql")
    assert repeat.splitlines()[-1] == "0", repeat
    assert test.psql("-c", "SELECT count(*) FROM orders.orders WHERE shipping_method IS NULL") == "0"
    assert test.psql("-c", "SELECT count(*) FROM fulfillment.artifact WHERE shipping_method IS NULL") == "0"
    assert test.psql("-c", "SELECT shipping_method FROM fulfillment.artifact WHERE order_id = 'matrix-expanded-legacy'") == "EXPRESS"
    print(json.dumps({"scenario": "expand_lock_recovery_and_backfill", "passed": True}), flush=True)


def concurrency_and_probes(test):
    test.psql("-c", "CREATE ROLE orders_runtime LOGIN; CREATE ROLE fulfillment_runtime LOGIN")
    test.psql("-v", "orders_role=orders_runtime", "-v", "fulfillment_role=fulfillment_runtime",
              "-f", "scripts/data-grants.sql")
    test.start("orders", "orders", test.order_port, "good-orders", SPRING_FLYWAY_ENABLED="false",
               SPRING_DATASOURCE_USERNAME="orders_runtime")
    test.start("worker", "fulfillment", test.worker_port, "good-worker",
               SPRING_DATASOURCE_USERNAME="fulfillment_runtime")
    with ThreadPoolExecutor(max_workers=12) as executor:
        acknowledgements = list(executor.map(lambda _: test.submit("concurrent-order"), range(24)))
    assert all(ack == acknowledgements[0] for ack in acknowledgements)
    test.wait_effect("concurrent-order", "good-worker")
    test.submit("concurrent-order", quantity=4, expected=409)
    request(test.order_port, "/orders", 400, fixture("v1", "zero-quantity", 0))
    probe = fixture("v1", "probe-attribution")
    path = "/internal/probes/orders"
    headers = {**PROBE_AUTH, "X-Worker-Revision": "probe-worker"}
    request(test.order_port, "/orders", 400, probe)
    request(test.order_port, path, 401, probe, {"X-Worker-Revision": "probe-worker"})
    probe_ack = request(test.order_port, path, payload=probe, headers=headers)
    assert probe_ack["status"] == "ACCEPTED"
    request(test.order_port, "/orders/probe-attribution", 404)
    time.sleep(1)
    assert test.effect("probe-attribution")["effects"] == 0
    assert test.psql("-c", "SELECT generation FROM orders.fulfillment_work WHERE order_id = 'probe-attribution'") == "0"
    test.start("probe-worker", "fulfillment", test.wrong_worker_port, "probe-worker",
               SPRING_DATASOURCE_USERNAME="fulfillment_runtime")
    probe_effect = test.wait_effect("probe-attribution", "probe-worker")
    status = request(test.order_port, path + "/probe-attribution", headers=PROBE_AUTH)
    assert status["acceptance_revision"] == "good-orders" and status["worker_revision"] == "probe-worker"
    assert status["status"] == "COMPLETED"
    orders_metrics = request(test.order_port, "/actuator/prometheus")
    worker_metrics = request(test.wrong_worker_port, "/actuator/prometheus")
    assert "orders_http_request_duration_seconds_bucket" in orders_metrics
    assert "fulfillment_completed_total" in worker_metrics
    print(json.dumps({"scenario": "concurrent_duplicate_and_probe_isolation", "attempts": 24,
                      "effect": probe_effect}), flush=True)
    test.stop("probe-worker")
    test.stop("worker")
    run("mvn", "-B", "-ntp", "-pl", "services/fulfillment", "-Dtest=FulfillmentWorkerIntegrationTest",
        "test", env=test.env)


def mixed_recovery(test):
    """Reconcile a known accepted set independently of the repair endpoint."""
    test.start("orders", "orders", test.order_port, "stable")
    test.start("worker", "fulfillment", test.worker_port, "worker")
    test.start("fault-orders", "bad", test.second_order_port, "missing-work")
    complete = [f"done-{i}" for i in range(5)]
    delayed = [f"queued-{i}" for i in range(5)]
    stranded = [f"missing-{i}" for i in range(10)]
    for item in complete:
        test.submit(item)
    original = {item: test.wait_effect(item, "worker") for item in complete}
    test.stop("worker")
    for item in delayed:
        test.submit(item)
    for item in stranded:
        ack = request(test.second_order_port, "/orders", payload=fixture("v1", item))
        assert ack["status"] == "ACCEPTED"
    test.stop("fault-orders")
    start = time.monotonic()
    preview = test.psql("-c", """
        SELECT o.order_id FROM orders.orders o
        LEFT JOIN orders.fulfillment_work w USING(order_id)
        LEFT JOIN fulfillment.artifact a USING(order_id)
        WHERE o.lane='live' AND w.work_id IS NULL AND a.order_id IS NULL ORDER BY o.order_id
        """).splitlines()
    assert set(preview) == set(stranded), preview
    receipts = {}
    def repair(item):
        command = {"repair_id": str(uuid.uuid5(uuid.NAMESPACE_URL, "lab/" + item)),
                   "reason": "Mixed recovery drill"}
        return request(test.order_port, "/internal/repairs/orders/" + item, payload=command, headers=REPAIR_AUTH)

    test.start("worker", "fulfillment", test.worker_port, "worker")
    for item in preview[:5]:
        receipts[item] = repair(item)
    test.wait_effect(preview[0], "worker")
    test.stop("worker")
    test.start("worker", "fulfillment", test.worker_port, "worker")
    for item in preview:
        result = repair(item)
        assert result == receipts.setdefault(item, result)
    for item in complete + delayed + stranded:
        test.wait_effect(item, "worker", deadline_seconds=30)
    for item in preview:
        assert repair(item) == receipts[item]
    assert all(test.effect(item) == original[item] for item in complete)
    counts = json.loads(test.psql("-c", """
        SELECT json_build_object('accepted', count(*), 'work', count(w.work_id),
            'completed', count(a.order_id), 'distinct_effects', count(distinct a.order_id),
            'repairs', count(r.repair_id), 'linked_repairs', count(*) FILTER (WHERE r.new_work_id=a.work_id))
        FROM orders.orders o LEFT JOIN orders.fulfillment_work w USING(order_id)
        LEFT JOIN fulfillment.artifact a USING(order_id)
        LEFT JOIN orders.repair_event r USING(order_id) WHERE o.lane='live'
        """))
    assert counts == dict(accepted=20, work=20, completed=20, distinct_effects=20, repairs=10, linked_repairs=10), counts
    inventory = json.loads(test.psql("-c", """
        SELECT json_agg(row_to_json(t) ORDER BY t.order_id) FROM (
            SELECT o.order_id, o.acceptance_revision, a.revision AS worker_revision, a.completed_at,
                   r.repair_id, a.work_id
            FROM orders.orders o JOIN fulfillment.artifact a USING(order_id)
            LEFT JOIN orders.repair_event r USING(order_id)
            WHERE o.lane='live'
        ) t
        """))
    for row in inventory:
        item = row["order_id"]
        if item in receipts:
            assert row["acceptance_revision"] == "missing-work"
            assert row["repair_id"] == str(uuid.uuid5(uuid.NAMESPACE_URL, "lab/" + item))
        else:
            assert row["acceptance_revision"] == "stable" and row["repair_id"] is None
    print(json.dumps({"scenario": "mixed-recovery", "inventory": inventory, "previously_complete": len(complete),
                      "queued": len(delayed), "repair_preview": preview, "worker_restarts_mid_batch": 1,
                      "repair_requests": 25, "verified": counts,
                      "preview_to_verified_seconds": round(time.monotonic() - start, 3)}))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scenario", choices=["mixed-recovery", "demo-good", "demo-silent-failure", "test-compat", "test"])
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="release-data-", dir="/tmp") as scratch:
        build(Path(scratch), args.scenario in {"test", "mixed-recovery", "demo-silent-failure"}, args.scenario == "test-compat")
        test = Scenario(scratch)
        try:
            test.start_database()
            if args.scenario == "mixed-recovery":
                mixed_recovery(test)
            if args.scenario == "test-compat":
                compatibility(test)
            if args.scenario in {"test", "demo-good"}:
                stable_demo(test)
            if args.scenario in {"test", "demo-silent-failure"}:
                fault_demo(test)
            if args.scenario == "test":
                concurrency_and_probes(test)
        except BaseException:
            test.logs()
            raise
        finally:
            test.close()


if __name__ == "__main__":
    main()
