# Ordinary-policy rollout capacity

Three live releases on 12 December 2026 reached 5% under `standard-v1`. Every attempt held at that stage. The 25%, 100%, and final stable stages still need a live passing run.

| Local configuration | Stage | Offered | Sent | Observed by Traefik | Highest candidate count in a recorded window |
| --- | ---: | ---: | ---: | ---: | ---: |
| [kind with PostgreSQL on the Mac](kind-attempt/verification.md) | 5% | 117,600 | 15,681 | 15,681 | 133 / 500 |
| [K3s with PostgreSQL on the Mac](k3s-attempt/verification.md) | 5% | 128,639 | 64,547 | 64,546 | 347 / 500 |
| [K3s with PostgreSQL in the Linux guest](vm-database-attempt/verification.md) | 5% | 38,446 | 14,783 | 14,783 | 248 / 500 |

Offered counts include dispatches and offers dropped before dispatch. Sent counts are client dispatches. Observed counts are tagged `POST /orders` records independently collected from Traefik. The candidate counts come from the controller’s revision-bound Prometheus evidence in individual 30-second windows. Each route snapshot confirms stable 95 / candidate 5. The attempts ran on the same 8 GB Apple M1. The kind run recovered from an initial snapshot timeout. The first K3s run continued its original AnalysisRun after a driver change. The last K3s run moved PostgreSQL and used one candidate pod at 5% to reduce cross-VM traffic and startup overhead. [Machine-readable comparison](summary.json)

The per-attempt directories include the release intent, route, AnalysisRun, controller audit, client counters, and filtered Traefik access records. To recheck the totals and gate states from those records, run `python3 verify-traffic.py` in this directory. [Verification script](verify-traffic.py)
