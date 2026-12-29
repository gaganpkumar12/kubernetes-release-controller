"""Opt-in, namespace-local Prometheus checks for the disposable network experiments."""
import json
import os
import shlex
import time
from pathlib import Path

from .probe import CASES
from .report import verify_trial


class Monitor:
    def __init__(self, kube, shell):
        self.shell = shell
        self.totals = {case: [0, 0] for case in CASES}
        rules = Path(__file__).resolve().parents[2] / "deploy/charts/observability/rules/network.yml"
        config = {"global": {"scrape_interval": "500ms", "scrape_timeout": "400ms",
                             "evaluation_interval": "500ms"},
                  "rule_files": ["/config/network.yml"],
                  "scrape_configs": [{"job_name": "network-drill", "metrics_path": "/metrics.txt",
                                      "static_configs": [{"targets": ["127.0.0.1:9105"]}]}]}
        kube("create", "-f", "-", payload={"apiVersion": "v1", "kind": "ConfigMap",
             "metadata": {"name": "drill-rules"}, "data": {"network.yml": rules.read_text(),
                                                          "prometheus.yml": json.dumps(config)}})
        containers = [
            {"name": "metrics", "image": "release-controller/network-probe:local",
             "command": ["python", "-m", "http.server", "9105", "--bind", "127.0.0.1", "--directory", "/metrics"],
             "volumeMounts": [{"name": "metrics", "mountPath": "/metrics"}]},
            {"name": "prometheus", "image": os.environ["DRILL_PROM_IMAGE"],
             "args": ["--config.file=/config/prometheus.yml", "--storage.tsdb.path=/data",
                      "--storage.tsdb.retention.time=1h", "--web.listen-address=127.0.0.1:9090"],
             "volumeMounts": [{"name": "config", "mountPath": "/config", "readOnly": True},
                              {"name": "data", "mountPath": "/data"}]}]
        for item in containers:
            item.update(imagePullPolicy="Never", resources={"limits": {"memory": "192Mi", "cpu": "500m"}},
                        securityContext={"allowPrivilegeEscalation": False, "capabilities": {"drop": ["ALL"]}})
        kube("create", "-f", "-", payload={"apiVersion": "v1", "kind": "Pod", "metadata": {"name": "monitor"},
             "spec": {"containers": containers, "restartPolicy": "Never", "automountServiceAccountToken": False,
                      "securityContext": {"runAsUser": 65534, "runAsGroup": 65534, "fsGroup": 65534},
                      "volumes": [{"name": "metrics", "emptyDir": {}}, {"name": "data", "emptyDir": {}},
                                  {"name": "config", "configMap": {"name": "drill-rules"}}]}})
        kube("wait", "--for=condition=Ready", "pod/monitor", "--timeout=100s", timeout=110)
        shell("monitor", "curl --retry 15 --retry-delay 1 --retry-connrefused -fsS --max-time 2 http://127.0.0.1:9090/-/ready")
        self.publish(None)
        self.wait(None)

    def publish(self, active):
        lines = []
        for case, (attempts, successes) in self.totals.items():
            labels = 'fault="' + case + '"'
            for name, value in (("unresolved", int(case == active)), ("detected_total", attempts),
                                ("verified_total", successes)):
                lines.append(f"network_drill_{name}{{{labels}}} {value}")
        data = shlex.quote("\n".join(lines) + "\n")
        self.shell("monitor", f"printf %s {data} >/metrics/next && mv /metrics/next /metrics/metrics.txt")

    def observed(self, active):
        # A failed scrape can also make a firing series disappear. Require positive
        # evidence that Prometheus actually observed the current round and phase.
        query = '{job="network-drill",__name__=~"up|network_drill_.*"}'
        raw = self.shell("monitor", "curl -fsS --max-time 2 -G --data-urlencode "
                         + shlex.quote("query=" + query) + " http://127.0.0.1:9090/api/v1/query")
        series = json.loads(raw)["data"]["result"]
        values = {(s["metric"]["__name__"], s["metric"].get("fault")): float(s["value"][1]) for s in series}
        if values.get(("up", None)) != 1:
            return False
        for fault, (attempts, verified) in self.totals.items():
            if (values.get(("network_drill_unresolved", fault)) != int(fault == active)
                    or values.get(("network_drill_detected_total", fault)) != attempts
                    or values.get(("network_drill_verified_total", fault)) != verified):
                return False
        return True

    def wait(self, active):
        deadline = time.monotonic() + 12
        while time.monotonic() < deadline:
            raw = self.shell("monitor", "curl -fsS --max-time 2 http://127.0.0.1:9090/api/v1/rules")
            groups = json.loads(raw)["data"]["groups"]
            rules = [r for g in groups for r in g["rules"] if r["type"] == "alerting"]
            if len(rules) == 2 and all(r["health"] == "ok" for r in rules):
                firing = [(r["name"], a["labels"].get("fault")) for r in rules
                          for a in r.get("alerts", []) if a["state"] == "firing"]
                if firing == ([("NetworkRecoveryPending", active)] if active else []) and self.observed(active):
                    return
            time.sleep(.2)
        raise RuntimeError(f"Prometheus did not confirm expected alert state for {active}")

    def detected(self, case):
        self.totals[case][0] += 1
        self.publish(case)
        self.wait(case)

    def verified(self, row):
        verify_trial(row)
        self.totals[row["case"]][1] += 1
        self.publish(None)
        self.wait(None)
