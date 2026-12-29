# What held the 5% release?

A Java driver offered 400 orders per second to a local kind cluster. Only **719 of 16,800** offers left the driver. All 719 appear at Traefik. Of those, 35 went to the canary (4.87%). The 5% split behaved as expected in aggregate. The driver had 120 requests in flight when it rejected each of the other 16,081 offers.

This measures where offers were lost. The data does not isolate a single cause of the slow responses. Raising the concurrency limit could increase pressure on the same database and node.

## 1. Trace the request path

| Observation | What it tells us |
|---|---|
| [Driver](kind/load-5.json) | 42 seconds, 719 dispatched, 16,081 rejected at the concurrency limit, zero rejected for being over 100 ms late. Client p95 including scheduling was 8,225 ms. |
| [Tagged Traefik requests](kind/traffic.jsonl.gz) | 697 downstream 499 responses and 22 HTTP 200s. The driver saw only 19 HTTP 200s and 700 transport failures or timeouts. A 499 means the downstream client disconnected. |
| [Window comparison](kind/load-5-diagnostic.json) | The 15:08:00 UTC bucket contained 387 routed requests and 19 canary requests. The expected canary count at 5% was 19.35. Some requests crossed UTC boundaries between their scheduled time and router arrival. |
| [Linux pressure](kind/node-pressure.txt) | At 15:08:09 UTC, the ten-second CPU, I/O and memory “some” pressure averages were 78.17%, 47.24% and 21.08%. The node cgroup recorded no throttling at that snapshot. It cannot rule out individual pod limits. |
| [Controller audit](kind/audit.json) | WAIT with STALE_EVIDENCE. The window ending at 15:08:30 UTC was collected more than 31 seconds later. Both HTTP observations were absent. This event cannot establish a server latency violation. |

The independent SQL snapshot below returned **718 accepted, 718 completed and 718 within 15 seconds**. This manual check was captured after the load stopped. The one remaining dispatch was absent at that instant. The client result alone would substantially undercount durable completions. Later harness runs automate the same query and timestamp it.

~~~sql
SELECT count(*), count(a.order_id),
       count(*) FILTER (WHERE a.completed_at <= o.accepted_at + interval '15 seconds')
FROM orders.orders o
LEFT JOIN fulfillment.artifact a USING (order_id)
WHERE o.order_id LIKE 'bench-32da70c5-ec57-46f3-9028-2c5589551a2d-%';
~~~

Recompute the report from the repository root with Python 3.9 or newer.

~~~bash
d=evidence/diagnostics/kind
python3 bench/diagnose.py "$d/load-5.json" --audit "$d/audit.json" \
  --router "$d/traffic.jsonl.gz" | diff - "$d/load-5-diagnostic.json"
~~~

**Scope.** The full GitOps experiment used Argo CD, Argo Rollouts, Traefik, PostgreSQL and Prometheus on a single Docker Desktop kind node on an 8 GB Apple M1 host. It used cached stable and healthy application images that predated the new service metrics. The tagged driver and router were active. The load was stopped manually during sustained pressure and Kubernetes API timeouts. The audit documents the observation before teardown. There was no verified 25%, 100% or final stable stage, and no fresh bad-candidate rollout in this experiment. The new automatic load stop and SQL collection were added after this run. A separate 100 requests/s loopback test used a 100 ms receiver, one slot and a 50% dispatch floor. The guard exited with status 3 after 20 seconds and 2,000 offers. It dispatched 178 requests and accounted for the other 1,822 as drops.

At 5% traffic a 500-sample canary window requires roughly 333.3 **routed** requests per second in expectation, plus headroom. Prometheus counts by revision. Router totals provide an independent check, never a substitute for the policy. In the three earlier [held attempts](../local/kind/healthy-standard/verification.md), peak candidate counts were 133, 347 and 248. All 14 windows with HTTP counts fell short. The original sample, error, latency, freshness and consecutive-window requirements remain intact.

## 2. Isolate the worker and driver

The [initial native run](native-baseline.json) completed 12,000 orders with a client p95 of 21 ms. Backlog grew from 11 to 19 so the run failed qualification. A [first poll sweep](poll-with-contention.json) overlapped other work and qualified once in six trials. The [repeat sweep](poll-native/summary.json) ran after cluster deletion, with no concurrent project builds during the measurement windows. Host load still varied. Each pair reversed the previous pair's order. Each trial used a new PostgreSQL instance and Java services, a five-second service warm-up, a cold measurement client, 120 in-flight slots and 12,000 offers over 30 seconds.

| Poll | Accepted in each run | Durable completion p99 in ms | Median p99 | Peak sampled pool waiters per run | Qualified |
|---|---|---|---|---|---|
| 50 ms | 11,987 / 11,437 / 11,574 | 94.40 / 1,052.73 / 670.88 | 670.88 ms | 36 / 60 / 98 | 0 of 3 |
| 10 ms | 12,000 / 12,000 / 11,608 | 30.64 / 18.80 / 441.60 | 30.64 ms | 0 / 0 / 93 | 0 of 3 |

All accepted orders completed. The two cleanest 10 ms runs had zero drops but backlog increased from 4 to 7 and from 5 to 6. No lock waiters were visible at the sampling instants. Faster polling helped completion latency in these pairs but the variance, pool contention and small sample make the effect size uncertain. Production configuration is unchanged. The native SQL qualification also checks end backlog, driver drops and acknowledgments. It is independent of rollout policy.

### Does a higher concurrency limit help?

For the [six concurrency runs](inflight-cold/summary.json) the polling interval stayed at 10 ms. All JVMs in this series used two active processors, first-tier compilation and a 256 MiB heap cap. This is a separate experiment from the poll sweep. All six server histograms placed p95 at or below the first 5 ms bucket, and the server counts matched the dispatches. The SQL and client measurements still varied.

| Maximum in flight | Drops in each 12,000-offer trial | Median completion p99 | Qualified |
|---|---|---|---|
| 64 | 67 / 123 / 51 | 40.11 ms | 0 of 3 |
| 120 | 40 / 11 / 0 | 28.35 ms | 1 of 3 |

The [qualifying run](inflight-cold/3-120/goodput.json) completed all 12,000 orders, with a client p95 of 2 ms, completion p99 of 19.28 ms and backlog decreasing from five to two. Across all trials 281 of 292 drops occurred in the first UTC bucket. Bucket lengths vary, so this observation motivates a client warm-up check without establishing a cause.

[Two follow-up trials](inflight-ready/summary.json) issued readiness GETs from all four Java HTTP clients before starting the clock. The 64-slot run dropped 85 offers and the 120-slot run dropped eight. Neither passed. This rules out preconnection as a sufficient fix in this lab. It remains opt-in.

For another full rollout, use a larger isolated node and a separate driver. Keep the same application digests and gates. First verify sustained routed throughput and collect revision-specific server p95, pool waiters and database I/O alongside node pressure. Preserve the three adjacent passing windows at each applicable stage and the final stable route. Repeat the fault release before claiming promotion and rollback are both verified.

## 3. Reproduce incidents and verify recovery

[Five isolated fault drills](incident.json) distinguish a wrong Service name, a broken selector, a wrong port, CPU throttling and a blocked database pool. The selector fault left zero ready endpoints. The port fault left one ready endpoint and a healthy direct pod. The same 32 MiB compression task took 0.58 s with one core, 7.60 s at 100 millicores and 0.56 s after restoring one core. The pool exercise observed three PostgreSQL lock waiters and four pending Hikari requests. All six reads recovered. Each drill required a fresh order and exactly one durable artifact.

A [second run on a fresh cluster](incident-retest.json) passed all five cases using cached local service images. The DNS drill reverted the typo in a temporary Git repository, then recorded separate timestamps for resolution, recovery and durable completion. The CPU task took 0.36 s, 4.50 s and 0.38 s across the same limits. Both runs demonstrated throttling on the controlled task. Neither attributes the earlier rollout stall to a specific pod.

[Mixed recovery](mixed-recovery.json) used five completed orders, five queued orders and ten missing work items. A worker restart and 25 repair calls produced ten linked repairs and 20 distinct effects. The five existing effects were unchanged. [Separate PostgreSQL point-in-time restores](pitr.json) checked the order and release audit databases using archived WAL. These timings cover local exercises only.

## 4. Compare policies offline

Run `mvn -B -pl control-plane -Dtest=PolicyReplayTest test`. For a saved export add `-DreplayAudit=/absolute/path/to/audit.json`. This executes the Java evaluator against recorded decisions and prints the input to the first identity veto. No cluster or database is required. New policy audit events include the exact evaluation context. Older exports lack the verification timestamp, so replay assumes the target was verified at the start of each ready window, uses the event clock and rebuilds the previous decision and unavailable interval.

The replay matched 19 historical decisions, including the fault, three earlier holds and this stale window. The [synthetic fixture](identity-fixture.json) adds three decisions from fully specified inputs. With 99 correct completions in 100, one late completion and one wrong revision both permit a passing streak under standard-v1. The offline alternative rejects an otherwise passing window with a wrong candidate revision immediately. It diverges at 00:00:30 UTC in the fixture. One late order still qualifies. Two wrong revisions in 100 already fail the original rule on the second consecutive breach. Keep the alternative offline until revision attribution has been validated during transitions and a versioned policy change is approved.

See the [runbook](../../runbooks/incident-lab.md) for commands, units, alert semantics and safety limits. The [AWS plan check](../../runbooks/aws-release.md) was exercised on synthetic plans only. No live EKS or RDS result is claimed.
