# Standard policy attempt with PostgreSQL in the Linux guest

Release `ade06312-775f-4f95-8702-2a7db9a5c0e2` ran in K3s 1.37.3 on the 8 GB Apple M1. PostgreSQL 18.6, Traefik, and the k6 driver shared the Linux guest. The release used two stable Orders pods and one candidate pod at 5%. The plan set two candidate pods before 100%. PostgreSQL reported synchronous commits, fsync, and full-page writes enabled. The release used `standard-v1`. [Durability settings](durability.json) · [Intent](intent.json) · [Rollout](held-rollout.json)

| Candidate stage | Offered | Dispatches | Observed by Traefik | Routed to candidate |
| --- | ---: | ---: | ---: | ---: |
| 5% | 38,446 | 14,783 | 14,783 | 739 |

The three complete gate windows recorded 248, 215, and 238 candidate HTTP requests against the 500-request minimum. Candidate server p95 was 334.6, 278.9, and 337.3 ms, respectively. The controller was still waiting for samples when the capacity run stopped. [Client counters](load-5.json) · [Router counters](router-observed.json) · [Gate audit](held-audit.json)
