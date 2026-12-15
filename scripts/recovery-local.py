#!/usr/bin/env python3
"""Run two isolated point-in-time recoveries using real archived PostgreSQL WAL."""
import argparse
from datetime import datetime, timezone
import importlib.util
import json
from pathlib import Path
import subprocess
import tempfile
import time
import uuid

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("data_local", ROOT / "scripts/data-local.py")
data = importlib.util.module_from_spec(spec)
spec.loader.exec_module(data)


class Instance:
    def __init__(self, directory, port, socket_dir, logfile):
        self.directory = directory
        self.port = port
        self.socket_dir = socket_dir
        self.logfile = logfile

    def start(self):
        data.run(data.postgres_bin("pg_ctl"), "-D", str(self.directory), "-l", str(self.logfile),
                 "-o", f"-p {self.port} -h 127.0.0.1 -k {self.socket_dir}", "-w", "start",
                 stdout=subprocess.DEVNULL)

    def stop(self):
        if (self.directory / "postmaster.pid").exists():
            data.run(data.postgres_bin("pg_ctl"), "-D", str(self.directory), "-w", "-m", "fast", "stop",
                     stdout=subprocess.DEVNULL)

    def connection(self, db):
        return ["-h", "127.0.0.1", "-p", str(self.port), "-U", "postgres", "-d", db]

    def psql(self, db, *args):
        return data.run(data.postgres_bin("psql"), *self.connection(db),
                        "-XAtq", "-v", "ON_ERROR_STOP=1", *args, capture_output=True).stdout.strip()


def write_fixture(instance, mode, key):
    if mode == "orders":
        sql = f"""
        INSERT INTO orders.orders (order_id, request_fingerprint, contract_version, items, acceptance_revision, lane)
         VALUES ('pitr-{key}', repeat('a',64),1,'[{{"sku":"pitr","quantity":1}}]','stable','live');
        """
    else:
        sql = f"""
        INSERT INTO release_intent(release_id,environment,cell_id,application,actor,policy_version,
                                   intent,status,created_at,changed_at)
        VALUES ('{key}','lab','cell-recovery-{key[:8]}','orders','lab','standard-v1',
                '{{"correlationId":"recovery"}}','REQUESTED',clock_timestamp(),clock_timestamp());
        INSERT INTO audit_event (release_id,occurred_at,actor,event_type,details)
        VALUES ('{key}',clock_timestamp(),'lab','REQUESTED','{{}}');
        """
    instance.psql(mode, "-c", sql)


def verify_query(mode):
    if mode == "orders":
        return "SELECT order_id FROM orders.orders ORDER BY order_id"
    return "SELECT release_id::text FROM audit_event ORDER BY release_id"


def trial(directory, mode):
    directory.mkdir()
    archive = directory / "archive"
    archive.mkdir()
    primary = Instance(directory / "primary", data.free_port(), directory, directory / "primary.log")
    restored = Instance(directory / "restore", data.free_port(), directory, directory / "restore.log")
    data.run(data.postgres_bin("initdb"), "-D", str(primary.directory), "-U", "postgres",
             "--auth=trust", "--no-locale", "--encoding=UTF8", stdout=subprocess.DEVNULL)
    config = primary.directory / "postgresql.conf"
    with config.open("a") as stream:
        stream.write(f"\narchive_mode=on\narchive_command='cp %p {archive}/%f'\n")
    try:
        primary.start()
        data.run(data.postgres_bin("createdb"), "-h", "127.0.0.1", "-p", str(primary.port), "-U", "postgres", mode)
        if mode == "orders":
            paths = sorted((ROOT / "services/orders/src/main/resources/db/migration").glob("V*.sql"))
        else:
            paths = [ROOT / "control-plane/src/main/resources/db/migration/V1__release_ledger.sql"]
        for entry in paths:
            primary.psql(mode, "-1", "-f", str(entry))
        data.run(data.postgres_bin("pg_basebackup"), "-h", "127.0.0.1", "-p", str(primary.port),
                 "-U", "postgres", "--checkpoint=fast", "-X", "stream", "-D", str(restored.directory))
        before = str(uuid.uuid4())
        after = str(uuid.uuid4())
        write_fixture(primary, mode, before)
        target_at = datetime.now(timezone.utc)
        target_lsn = primary.psql(mode, "-c", "SELECT pg_create_restore_point('release_safe')")
        write_fixture(primary, mode, after)
        fault_at = datetime.now(timezone.utc)
        wal_segment = primary.psql(mode, "-c", f"SELECT pg_walfile_name('{target_lsn}')")
        primary.psql(mode, "-c", "SELECT pg_switch_wal()")
        deadline = time.monotonic() + 30
        while not (archive / wal_segment).is_file() and time.monotonic() < deadline:
            time.sleep(.1)
        if not (archive / wal_segment).is_file():
            raise RuntimeError("WAL archive did not receive the restore point")

        (restored.directory / "recovery.signal").touch()
        # Clone explicit restores from the immutable archived WAL, never a live source.
        with (restored.directory / "postgresql.conf").open("a") as stream:
            stream.write(f"""
archive_mode=off
restore_command='cp {archive}/%f %p'
recovery_target_name='release_safe'
recovery_target_action='promote'
recovery_target_timeline='current'
""")
        started = time.monotonic()
        restored.start()
        restored_rows = restored.psql(mode, "-c", verify_query(mode)).splitlines()
        source_rows = primary.psql(mode, "-c", verify_query(mode)).splitlines()
        expected = f"pitr-{before}" if mode == "orders" else before
        if restored_rows != [expected] or len(source_rows) != 2 or expected not in source_rows:
            raise RuntimeError("Restored state diverged from the recovery boundary")
        return {"database": mode, "restore_point_lsn": target_lsn, "restore_point_at": target_at.isoformat(),
                "fault_after_restore_point_at": fault_at.isoformat(),
                "restore_point_to_fault_seconds": (fault_at - target_at).total_seconds(),
                "restore_start_to_verified_seconds": time.monotonic() - started,
                "source_ids": source_rows, "restored_ids": restored_rows}
    finally:
        restored.stop()
        primary.stop()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=ROOT / "evidence/local/recovery.json")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="release-pitr-") as directory:
        scratch = Path(directory)
        try:
            evidence = [trial(scratch / mode, mode) for mode in ("orders", "audit")]
        except (subprocess.CalledProcessError, RuntimeError):
            for logfile in scratch.glob("*/*.log"):
                print(logfile.name)
                print(logfile.read_text(errors="replace")[-5000:])
            raise
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(evidence, indent=2) + "\n")
        print(json.dumps(evidence))


if __name__ == "__main__":
    main()
