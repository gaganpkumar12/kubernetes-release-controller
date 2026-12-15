# Standard policy capacity attempt in K3s

Release `301743e8-c621-4653-b555-4764ce854b20` reached 5% on `standard-v1` using K3s 1.37.3 on the same 8 GB Apple M1. Argo CD synced an immutable candidate commit, and Traefik loaded stable 95 / candidate 5. The healthy baseline and candidate each used two Orders pods. PostgreSQL remained on the Mac and committed synchronously. [Intent](intent.json) · [Loaded route](stage-5-routes.json) · [Rollout state](held-rollout.json)

| Candidate stage | Offered | Dispatches | Observed by Traefik | Routed to candidate |
| --- | ---: | ---: | ---: | ---: |
| 5% | 128,639 | 64,547 | 64,546 | 3,227 |

The totals cover two tagged sessions against the same AnalysisRun. The first used the Java driver through Docker Desktop’s published port. The second used k6 from within the Linux guest against the Traefik service. k6 offered 70,259 requests and dispatched 39,798. The remaining requests were dropped before dispatch when the driver had no free virtual users. The release ledger recorded 257–347 candidate requests in its completed 30-second HTTP windows against the 500-request minimum. It was still waiting for samples when the capacity run stopped. [Java client counts](java-load-5.json) · [k6 client counts](load-5.json) · [Router counts](router-observed.json) · [Gate audit](held-audit.json) · [k6 arrival-rate counters](https://grafana.com/docs/k6/latest/using-k6/scenarios/concepts/dropped-iterations/).
