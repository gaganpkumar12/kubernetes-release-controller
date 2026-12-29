# Diagnose an accepted order that never finishes

Use only disposable local resources. The test creates a random namespace with an isolated database, Orders, Fulfillment and a client. It never needs the default Kubernetes context or AWS. Each recovery must pass a fresh POST, a completed status read through the Service, and an independent count of exactly one PostgreSQL artifact.

For measured DNS failure, socket exhaustion, packet loss and endpoint removal use the [separate network drill](network-drill.md). It records fault detection, route recovery and a verified order on a monotonic clock.

## Run the five incidents

With Docker, kind, kubectl, Git and Python 3 on PATH, run from the repository root.

~~~bash
export KIND_NAME=release-controller-incident
make drill-incidents
~~~

The default builds the services. If local stable images are already available, use
~~~bash
KIND_BUILD_IMAGES=false KIND_NATIVE_IMPORT=true make drill-incidents
~~~

The native import path works with Docker's platform-specific save support on single-node arm64 or amd64 kind clusters when an all-platform import encounters a missing digest. The lab uses the PostgreSQL 18.2 Alpine image locally. It checks the loopback server and kind node name before creating test pods. The test namespace is removed on exit. Evidence is stored under .kind/$KIND_NAME/evidence. Remove only the dedicated cluster after the exercise with the same KIND_NAME and make kind-down.

## Triage from the caller outward

For live inspection during a drill use a second shell. Set NS to the printed incident namespace. The first commands read state. No step needs access to production.

~~~bash
export KIND_NAME=release-controller-incident
export KUBECONFIG="$PWD/.kind/$KIND_NAME/kubeconfig"
kubectl get namespaces
kubectl -n "$NS" get pods,service,endpointslices -o wide
kubectl -n "$NS" exec client -- nslookup orders
kubectl -n "$NS" get service orders -o yaml
kubectl -n "$NS" get endpointslices -l kubernetes.io/service-name=orders -o yaml
kubectl -n "$NS" exec orders -- netstat -lnt
kubectl -n "$NS" exec client -- curl -fsS http://orders:8080/actuator/health/readiness
~~~

1. **Name resolution.** A misspelled client destination gives NXDOMAIN while the correct name resolves from the same pod. Check service spelling and namespace before changing DNS. The lab commits a broken destination in a temporary Git repository, reverts the commit and checks the corrected hostname from the original client. It then verifies a fresh order through the Service. The two hashes identify temporary commits and disappear with that repository.
2. **Selector.** DNS resolves but zero ready endpoints appear after the fixture changes the selector. Check labels against the Service selector and pod readiness. An empty EndpointSlice can contain null endpoints. Reapply the known selector, wait for the ready endpoint, then verify the Service.
3. **Target port.** An endpoint is ready while the Service fails. Check the port mapping against the socket inside the pod. In this lab the Service forwards to 8099 while the pod listens on 8080. Direct pod access confirms the application is healthy. Restore the target and repeat through the Service.
4. **CPU.** Compare the same 32 MiB compression task at one core, 100 millicores and one core again. Read changes in nr_throttled and throttled_usec from cgroup v2. This isolates quota effects on a fixture. It does not establish that CPU caused a separate application incident.
5. **Database.** A 12-second lock in the disposable database blocks six reads against a three-connection pool. Confirm PostgreSQL Lock waits and pending Hikari requests. The transaction rolls back automatically. Require all reads to finish and submit a new order. The pool gauge includes other simultaneous users, such as readiness checks.

For a real investigation, record the release revision, first symptom, failing hop, customer impact, corrective change, restored route and last repaired order separately. The JSON drill duration includes setup, injected faults and verification. Do not use it as production mean time to recovery.

## Reproduce a stalled rollout

From the repository root run the saved evidence replay first.

~~~bash
base=evidence/local/kind/healthy-standard
python3 "$base/verify-traffic.py"
run="$base/k3s-attempt"
python3 bench/diagnose.py "$run/java-load-5.json" "$run/load-5.json" \
  --router "$run/stage-5-traefik.jsonl.gz" --audit "$run/held-audit.json"
~~~

Set KIND_NAME to the same release lab in both shells. Follow deploy/kind/README.md for the full stack. Use scripts/kind-pressure.sh 40 to collect 40 timestamps of Linux VM CPU, I/O and memory pressure and cumulative kind-node CPU counters at ten-second intervals. This deliberately excludes workload environment variables. Capture the output in a file for time correlation.

To bound the load on a small lab, set `KIND_MIN_DISPATCH_PCT=10` before running the good scenario. After two consecutive ten-second intervals below 10% dispatch the driver drains, writes its manifest and exits with status 3. The default is 0, which disables this stop. Inspect the manifest and the independent database snapshot in load-5-effects.json before retrying. A client timeout alone cannot tell you whether an order committed. The stop affects the load driver only. Follow the rollout to a terminal state or remove the disposable cluster.

The optional KIND_STAGE5_WAIT_SECONDS bounds how long the test harness waits to observe 25% traffic. The default remains 800 seconds. An earlier observation cutoff returns a nonzero status and keeps the audit if available. It neither changes policy nor aborts the controller. A short lab must be torn down or observed through its terminal state. The normal good scenario requires live 5%, 25%, 100% and stable evidence.

For each stage, the driver marks requests with the run prefix and stage. The Traefik lab retains just those two request headers. The collector discards untagged requests and saves selected fields in traffic.jsonl. A disrupted log stream can undercount requests. Inspect router-stream.log and the process exit status before attributing missing requests to networking. The final diagnostic joins the run to its audit and log counts. A missing input is unknown.

- Offered = posted + dropped_late + dropped_inflight_full. When both conditions hold, the driver assigns the drop to lateness first. A dispatch over 100 ms behind schedule fails admission.
- Each 30-second UTC bucket uses scheduled offer time. The first and last buckets can be partial. HTTP time starts in the executor. Dispatch delay starts at the intended offer time. Overall p95 includes both. Percentiles cannot be added. Millisecond histograms saturate at 10,001 ms and -1 means no dispatch.
- At 5% the expected routed rate for 500 candidate samples in 30 s is about 333.3 requests/s. Allow headroom. Compare aggregate router share with the controller's separate revision-bound Prometheus windows. Only a window with adequate samples can trigger an HTTP latency verdict.
- If late drops dominate, inspect scheduling and generator load. For full in-flight slots compare service and client latency with pool waits before increasing concurrency. When both cohorts slow together, inspect shared database and node pressure. Keep 500 samples, 250 ms p95, error limits and business gates unchanged.

## Compare one setting at a time

~~~bash
make compare-poll
export JAVA_TOOL_OPTIONS="-XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1 -Xmx256m"
python3 bench/compare.py --vary inflight --values 64 120 --fixed-poll-ms 10 --output .local/inflight-run
python3 bench/compare.py --vary inflight --values 64 120 --fixed-poll-ms 10 --repeats 1 \
  --preconnect --output .local/inflight-preconnected
unset JAVA_TOOL_OPTIONS
~~~

For one native trial, use `make bench-cell RATE=400 WORKER_POLL_MS=10 CELL_BENCH_OUT=.local/quick-poll`. To vary this in kind, set `KIND_WORKER_POLL_MS=10` **before first bootstrap** of a fresh local GitOps fixture. Check the committed fulfillment values. Existing fixtures retain their original revision. Faster polling can increase idle database traffic, so the native benchmark keeps its 50 ms default. The worker itself falls back to 100 ms when no override is supplied.

Use fresh output directories. The extra JVM settings bound the driver and build processes on a small host. Run those commands in a dedicated shell if you already use JAVA_TOOL_OPTIONS. The optional preconnection sends one GET per Java HTTP client per target to the same listener at /actuator/health/readiness and requires HTTP 200. It runs before the timer and never posts an order. Use this only where that route is available. With a synchronized start, allow time for all readiness checks.

The server p95 upper bound comes from the change in the Orders POST histogram between the end of warm-up and completion of the measured requests. It excludes readiness calls. Compare the observed server count with the dispatched count. A missing histogram, an apparent counter reset, or a quantile above the final finite bucket cannot establish a finite bound. The SQL verifier separately measures acceptance to durable fulfillment.

Each run builds once. Each trial uses a fresh native PostgreSQL database and a new service pair. By default it warms the services for five seconds with a separate Java process, measures 400 scheduled requests/s for 30 seconds and reverses trial order on alternating pairs. By default the measured client starts cold. Keep hardware and competing workloads fixed. Each directory retains driver windows, sampled PostgreSQL and Hikari state, and the original independent SQL qualification result. The comparison itself may finish successfully even when some qualification results are false. Inspect every passes field. A lower p99 does not compensate for a growing backlog, dropped offers or missing effects.

## Monitor the business outcome

Prometheus loads the chart's release.yml. The control plane publishes only committed, valid probe samples. The current-window success ratio uses cohorts with at least 100 attempts and an observation under 60 seconds old. A 99% objective corresponds to a 1% error allowance. A burn ratio of 2 means a 2% miss rate for that window. It is a short-window signal, not a monthly availability figure. The graph is per observer and cohort. During a takeover an old observer's last measurement ages out. Gate decisions remain authoritative in the release ledger.

- FulfillmentDeadlineMissed indicates a sufficiently sampled cohort below 99% completion for 10 seconds. Inspect order and worker revisions, age of probe results, work rows and artifacts.
- OrdersConnectionPoolWaiting indicates persistent pool contention. Inspect active database waits. A larger pool can increase load on the same blocked database.
- ReleaseTelemetryUnavailable indicates failed scrape targets or absence of the release-cell job for 30 seconds. Check discovery labels, endpoints and readiness. The controller handles missing evidence independently.
- The pending work gauge counts the live queue every ten seconds. Use max across worker replicas sharing the database. Missing samples are unknown. The dashboard uses the share of failing terminal stage decisions, which is different from the share of releases rolled back.

Run make test-alerts with promtool installed. The fixture includes an HTTP success stream with 0/130 timely candidate completions and 130/130 stable completions. Alert evaluation stays inside Prometheus. No external notification destination is configured.
