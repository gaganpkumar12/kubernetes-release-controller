# Verified healthy rollout on an 8 GB Mac

Release `77069406-c639-47bd-95bf-5ef408b89354` progressed from 5% to 25% to 100% and reached **STABLE** on 27 December 2026. The [ledger](promoted-audit.json) records the request at 14:10:59 UTC and promotion at 14:19:21 UTC. [Argo CD](gitops.json) reported all three applications synced and healthy. The [promoted ReplicaSet](promoted-rollout.json) was `65f5b759c8`. The [final route](promoted-routes.json) returned to 100% stable after that revision became stable.

The lab ran on Apple Silicon in a single K3s node inside Docker Desktop with about 3.8 GiB of Linux memory. The GitOps fixture uses the environment name `kind`. Stable and candidate used identical application code with distinct image identities. This exercises release mechanics with a known-good candidate. It does not establish production capacity or validate a functional change.

## The nine passing windows

Each row shows the three consecutive 30-second windows that earned a stage pass under `standard-v1`. See the [verification report](verification.json) for timestamps, AnalysisRun UIDs, digests and the GitOps revision.

| Weight | Candidate HTTP samples | Candidate p95 in ms | On-time candidate probes | Candidate / total routed POSTs |
| --- | --- | --- | --- | --- |
| 5% | 527, 522, 548 | 45.61, 41.85, 42.10 | 445 / 445 | 1,586 / 31,721 |
| 25% | 2,367, 2,450, 2,372 | 46.36, 30.19, 39.58 | 446 / 446 | 7,211 / 28,844 |
| 100% | 2,551, 2,510, 2,520 | 11.44, 20.25, 9.51 | 448 / 448 | 7,589 / 7,589 |

The HTTP gate uses Prometheus measurements. Route counts use Traefik request start times within those same intervals. Scrape timing can make the counts differ. At 100% the evaluator reused the passing 25% stable p95 of 45.59 ms. Business probes continued on both revisions. Two early 25% windows had insufficient probe counts around startup and restart. The first 100% window had 98 probes. None of those windows earned credit.

At 25%, the [initial route](stage-25-before-sync-routes.json), [same-commit resync](stage-25-after-sync-routes.json) and [controller restarts](stage-25-after-restart-routes.json) all showed 75% stable and 25% canary. Replaying the prior analysis Job returned [STALE_ANALYSIS_RUN](stale-job-replay.json).

## End-to-end accounting

| Driver | Offered | Dropped before dispatch | Routed | Client HTTP 200 | Transport errors | Completed within 15 s |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 5% | 52,930 | 6,410 | 46,520 | 46,519 | 1 | 46,520 |
| 25% | 67,660 | 8,144 | 59,516 | 59,513 | 3 | 59,516 |
| 100% | 12,495 | 122 | 12,373 | 12,373 | 0 | 12,373 |
| Total | 133,085 | 14,676 | 118,409 | 118,405 | 4 | 118,409 |

The closed-loop release decision is separate from the open-loop load generator. Client-side drops are lost offers. The four transport errors left the client uncertain, while router and database totals reconciled by unique load prefix. The [filtered router log](traffic.jsonl.gz) records HTTP 200 for every routed POST. PostgreSQL retained [synchronous commits and fsync](durability.json). Full driver intervals include transitions. For example, the 100% driver continued for 404 stable requests after promotion, outside its passing windows. See the `load-*-effects.json` and `load-*-diagnostic.json` files.

## Why the first release rolled back

The [earlier audit](rejected/git-converged-audit.json) shows that the first release passed 5% and 25%. At 100% it recorded consecutive p95 values of 18.95 and 21.16 ms against a relative limit of 10.91 ms. The controller failed the release and restored the old stable revision. A Git revert brought the fixture back to CONVERGED. The earlier 5% run also contains a separate capacity stop, saved under `rejected/earlier-*`.

The initial profile offered 125/s at 25% and 85/s at 100%, raising expected candidate traffic from 31.25/s to 85/s. The successful run offered 340/s at 25% and 85/s at 100%, holding expected candidate traffic at 85/s. The new run measured its own stable baseline under that load. The two runs had different host conditions and baselines, so the result does not prove lower application latency. No policy threshold, timeout, sample minimum or required streak changed.

## Verify offline

Run these from the repository root. The Java replay matched all 13 decisions for the promoted release and 16 for the rolled-back release with recorded contexts.

~~~bash
make test-compact
python3 bench/promotion.py evidence/compact
mvn -B -pl control-plane -Dtest=PolicyReplayTest -DreplayAudit="$PWD/evidence/compact/promoted-audit.json" test
mvn -B -pl control-plane -Dtest=PolicyReplayTest -DreplayAudit="$PWD/evidence/compact/rejected/git-converged-audit.json" test
~~~

The export contains the release ledgers, selected Kubernetes and Traefik fields, and load reports. It excludes the private kubeconfig, credentials, Git fixture and raw pod specifications. Follow the [runbook](../../runbooks/compact-rollout.md) to repeat the lab.
