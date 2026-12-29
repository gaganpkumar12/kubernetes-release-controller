"""One fault per Linux process. Run only in the disposable client pod."""
from contextlib import contextmanager
from datetime import datetime, timezone
import errno
import http.client
import ipaddress
import json
import os
import resource
import select
import signal
import socket
import subprocess
import sys
import time

INTERVAL = 0.2
TIMEOUT = 0.6
CASES = {"dns": "dns_error", "connections": "EMFILE", "loss": "timeout", "endpoints": "refused"}


def check(ok, message):
    if not ok:
        raise RuntimeError(message)


def probe(address):
    # No connection reuse or name cache between observations.
    conn = http.client.HTTPConnection(address, 8080, timeout=TIMEOUT)
    try:
        conn.request("GET", "/actuator/health/readiness")
        with conn.getresponse() as reply:
            if reply.status == 200 and json.loads(reply.read()).get("status") == "UP":
                return "ok"
            return f"http_{reply.status}"
    except socket.gaierror:
        return "dns_error"
    except ConnectionRefusedError:
        return "refused"
    except (TimeoutError, socket.timeout):
        return "timeout"
    except OSError as exc:
        return errno.errorcode.get(exc.errno, "socket_error")
    finally:
        conn.close()


def notify(action):
    print(json.dumps({"action": action}), flush=True)


def ack():
    check(select.select([sys.stdin], [], [], 20)[0] and sys.stdin.readline() == "ok\n",
          "Host did not confirm the diagnostic")


def iptables(*args):
    return subprocess.check_output(["iptables", "-w", "2", *args], text=True, timeout=4)


@contextmanager
def drop(destination, port, protocols, evidence):
    # The pod has its own network namespace. Never flush or replace an existing chain.
    original = iptables("-S", "OUTPUT")
    rules = []
    try:
        for protocol in protocols:
            rule = ["-d", destination, "-p", protocol, "--dport", str(port), "-j", "DROP"]
            iptables("-I", "OUTPUT", *rule)
            rules.append(rule)
        yield
        lines = iptables("-vnxL", "OUTPUT").splitlines()
        evidence["drops"] = {proto: sum(int(parts[0]) for parts in map(str.split, lines)
                                       if len(parts) >= 10 and parts[2:4] == ["DROP", proto]
                                       and parts[8] == destination and parts[-1] == f"dpt:{port}")
                             for proto in protocols}
        check(sum(evidence["drops"].values()) > 0, "No matching kernel drops")
    finally:
        for rule in reversed(rules):
            iptables("-D", "OUTPUT", *rule)
        check(iptables("-S", "OUTPUT") == original, "Output rules changed")
        evidence["rules_restored"] = True


@contextmanager
def exhaust(ip, evidence):
    # Bound this process to 16 descriptors. No node sysctls or server limits change.
    previous = resource.getrlimit(resource.RLIMIT_NOFILE)
    held = []
    try:
        resource.setrlimit(resource.RLIMIT_NOFILE, (16, previous[1]))
        for _ in range(16):
            try:
                conn = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            except OSError as exc:
                if exc.errno != errno.EMFILE:
                    raise
                break
            held.append(conn)
            conn.settimeout(TIMEOUT)
            conn.connect((ip, 8080))
        check(0 < len(held) < 16, "No bounded descriptor exhaustion")
        # First byte of Linux tcp_info is the TCP state (1 = ESTABLISHED).
        check(all(conn.getsockopt(socket.IPPROTO_TCP, socket.TCP_INFO, 1)[0] == 1 for conn in held),
              "Held sockets did not establish")
        evidence.update(soft_limit=16, connected_sockets=len(held))
        yield
    finally:
        for conn in held:
            conn.close()
        resource.setrlimit(resource.RLIMIT_NOFILE, previous)
        evidence["limit_restored"] = resource.getrlimit(resource.RLIMIT_NOFILE) == previous


@contextmanager
def detach():
    # Only the host owns kubectl credentials. Observe while its Service patch propagates.
    notify("detach")
    try:
        yield
    finally:
        notify("restore")


def run(case, service, pod, dns, host):
    evidence, samples = {}, []
    fault = {
        "dns": lambda: drop(dns, 53, ("udp", "tcp"), evidence),
        "connections": lambda: exhaust(service, evidence),
        "loss": lambda: drop(service, 8080, ("tcp",), evidence),
        "endpoints": detach,
    }[case]
    # Use a numeric destination for descriptor exhaustion so DNS can't mask EMFILE.
    target = service if case == "connections" else host
    origin = time.monotonic_ns()
    utc = datetime.now(timezone.utc).isoformat()
    next_probe = origin

    def elapsed():
        return (time.monotonic_ns() - origin) // 1000

    def observe(phase, expected, count):
        nonlocal next_probe
        deadline, streak = time.monotonic() + 15, 0
        while time.monotonic() < deadline:
            time.sleep(max(0, (next_probe - time.monotonic_ns()) / 1e9))
            begin = elapsed()
            next_probe = time.monotonic_ns() + int(INTERVAL * 1e9)
            result = probe(target)
            end = elapsed()
            samples.append(dict(phase=phase, start_us=begin, end_us=end, result=result))
            if result == expected:
                streak += 1
                if streak == count:
                    return end
            else:
                streak = 0
                if phase == "fault":
                    check(result == "ok", f"Unexpected failure signature {result}, wanted {expected}")
        raise RuntimeError(f"Missing {phase} confirmation: {samples[-3:]}")

    check(socket.gethostbyname(host) == service, "Unexpected DNS answer")
    observe("baseline", "ok", 3)
    injected = elapsed()
    with fault():
        detected = observe("fault", CASES[case], 2)
        if case == "dns":
            check(probe(service) == "ok", "Service by IP also failed")
            evidence["service_ip_healthy"] = True
        elif case in ("loss", "endpoints"):
            check(socket.gethostbyname(host) == service and probe(pod) == "ok", "DNS or pod also failed")
            evidence.update(dns_healthy=True, direct_pod_healthy=True)
        notify("diagnose")
        ack()
        repair = elapsed()
    recovered = observe("recovery", "ok", 3)
    check(socket.gethostbyname(host) == service, "DNS answer changed")
    notify("verify")
    ack()
    return dict(case=case, started_utc=utc, verified_us=elapsed(), injected_us=injected, detected_us=detected,
                repair_us=repair, recovered_us=recovered, evidence=evidence, samples=samples)


if __name__ == "__main__":
    signal.alarm(65)
    check(os.getenv("NETWORK_LAB") == "isolated-client", "Missing lab marker")
    case, service, pod, dns, host = sys.argv[1:]
    for address in (service, pod, dns):
        check(ipaddress.IPv4Address(address).is_private, "Expected local cluster addresses")
    print(json.dumps(run(case, service, pod, dns, host)), flush=True)
