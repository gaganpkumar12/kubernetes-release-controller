# Local fulfillment capacity comparison

The same kind cell used one Orders JVM per revision, one fulfillment worker, PostgreSQL and real Traefik routing at 5% canary weight. The cell used a 24-connection Orders pool and a 192 MiB maximum heap per JVM. Prometheus supplied the gate evidence. The verification run omitted Grafana. A stable-only 30-second pilot acknowledged 11,971 of 12,000 offers. Its independent SQL read found 11,971 durable effects within 15 seconds. [Pilot driver](pilot-load.json) · [Pilot effects](pilot-orders.json)

The worker changed from one completion transaction per claim to one transaction per available batch. Every completed claim retains its owner, lease, generation and revision checks. A failed artifact write rolls back that batch, and the scheduler retries its claims individually.

| First 90 seconds at 400 offers/sec and 5% candidate | Per-claim commits | Batched commits |
| --- | ---: | ---: |
| Orders accepted during offers | 24,222 | 14,964 |
| Durable completions during offers | 5,443 | 14,875 |
| Observed durable completions/sec during offers | 60.48 | 165.28 |
| Orders completed within 15 seconds of acceptance | 1,250 | 14,964 |

The paired result uses independent queries over the first 90 seconds of each driver's offer interval. The original worker's remaining backlog drained after the worker was replaced. The batched run produced more durable effects and accepted fewer HTTP requests on this workstation. Both runs held at 5% under the unchanged HTTP gate. The complete driver reports retain drops and client latency. [Before load](before-load.json) · [Before SQL](before-first-90s.json) · [After load](after-load.json) · [After SQL](after-first-90s.json)

The first rollout held for five measured windows. The operator aborted it, then reconciled the original revision through Git. The newly bootstrapped worker reduced the remaining queue from 8,026 to zero across 13 seconds of sampled readbacks. [First release audit](before-audit.json) · [First release convergence](before-converged.json) · [Queue readback](queue-drain.txt)

A shorter queue at the client reduced its p95 to 533 ms at 375 offers/sec while the rollout still held at 5%. The monitoring outage then removed every ready Prometheus endpoint. A subsequent window held with `MISSING_METRIC` and 148 of 148 completed candidate business probes. Traefik still reported 95% stable and 5% canary. Prometheus was restored after the capture. [Paced load](paced-retry-load.json) · [Missing endpoints](outage-metrics-endpoints.json) · [Outage audit](outage-audit.json) · [Loaded route](outage-held-routes.json)

After Prometheus recovered, the drill suspended each Orders JVM separately until Kubernetes marked the pod unready, then resumed it. The release audit recorded `TARGET_NOT_READY` and `TARGET_READY` at 5% for each change. The release never advanced during either interruption. [Canary pod](canary-unready-pod.json) · [Canary audit](canary-readiness-audit.json) · [Stable pod](stable-unready-pod.json) · [Stable audit](stable-readiness-audit.json)

The standard policy committed `TELEMETRY_TIMEOUT` 600.73 seconds after the stage started. An intermediate Git sync had already displaced the candidate weight in the original route configuration. The operator reverted the release commit, synced it twice, and confirmed the ledger reached `CONVERGED` with 100% stable routing. [Timeout audit](after-audit.json) · [Reverted release](after-converged.json) · [Loaded route](after-converged-route.json)
