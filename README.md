# Kubernetes release controller

A Java 21 and Spring Boot project that detects an order workflow regression even when requests keep returning HTTP 200. PostgreSQL records the order and its fulfillment separately. A release earns promotion by producing durable fulfillment on the expected revisions and meeting HTTP reliability and latency gates.

## Diagnose a stalled release

Start with the [incident lab and troubleshooting guide](runbooks/incident-lab.md) and [measured results](evidence/diagnostics/README.md). The driver separates scheduling delays, full in-flight slots and HTTP time. The release policy still uses revision-specific Prometheus observations and durable fulfillment.

~~~bash
make test-diagnostics          # Replay saved gate evidence and check load accounting
make compare-poll              # Compare 50 ms and 10 ms worker polling in six native trials
make drill-mixed               # Recover a mixed order batch across a worker restart
make test-alerts               # Run Prometheus rule fixtures with promtool
mvn -B -pl control-plane -Dtest=PolicyReplayTest test  # Replay audits offline
~~~

For the disposable Kubernetes lab use a separate cluster name. It needs Docker, kind, kubectl, Git and Python. The command builds two service images and provisions a local database inside the test namespace.

~~~bash
export KIND_NAME=release-controller-incident
make drill-incidents
make kind-down
~~~

## Measure Linux network failures on an 8 GB Mac

Run `make drill-network` for three rounds of DNS isolation, client socket exhaustion, TCP packet loss and Service endpoint removal in a disposable Kubernetes cluster. Use `NETWORK_ENGINE=kind make drill-network` with a cached kind node. Each repair must pass three health checks and complete a new order with one durable fulfillment artifact. No rollout or production access is required.

Read the [network drill guide](runbooks/network-drill.md) and [measured timings](evidence/network/README.md). Run `make test-network` to check saved measurements offline.

## Run the local proof

Install Java 21, Maven, Python 3.9 or later, and PostgreSQL client and server binaries. The native demos create disposable PostgreSQL clusters on loopback and start the actual Spring Boot services.

```bash
make demo-good
make demo-silent-failure
make test
make test-compat
```

The first demo checks one accepted order, one work item, and one downstream artifact. The second runs a separately built sandbox candidate. It receives the same acceptance response, then checks the database after 15 seconds, restarts the stable binary, and repairs the stranded order once. The compatibility matrix packages separate legacy and expanded binaries and tests the four writer/worker pairs against the expanded schema.

For a stack that stays running, install Docker with Compose and run `make up`. Orders is on `127.0.0.1:8081`, fulfillment health on `8082`, the control plane on `8083`, and Prometheus on `9090`. Compose writes generated credentials to the ignored `.local/runtime.env`.

```bash
curl -fsS http://127.0.0.1:8081/orders \
  -H 'Content-Type: application/json' \
  --data '{"order_id":"my-first-order","contract_version":1,"items":[{"sku":"book","quantity":1}]}'
curl -fsS http://127.0.0.1:8081/orders/my-first-order
make down
```

The second call can initially show `ACCEPTED` while the worker claims the work. `COMPLETED` includes the persisted completion time and worker revision.

## Run the healthy rollout on an 8 GB Mac

[Verified 5% → 25% → 100% → STABLE on an 8 GB Mac](evidence/compact/README.md). The saved audits cover a latency rollback followed by a successful release under the same standard policy. Replay both offline or inspect the nine passing windows and the client, router and database counts.

Use `make rollout-compact` for the [single-node K3s lab](runbooks/compact-rollout.md). It builds fresh local images and checks the stable service before submitting a release. The controller, traffic weights and standard policy remain the same. After collecting evidence run `make compact-down` to remove this lab.

## Run GitOps on one machine

Install Docker, kind, Helm, kubectl, Git, curl, jq, and an OpenSSL CLI. The default sandbox creates a dedicated kind cluster and a local Git repository with real commits. Keep their runtime state outside version control.

```bash
make test-rollout-kind
make demo-low-samples
make kind-down
```

The first command runs a bad and a healthy rollout using Argo CD, Argo Rollouts, Traefik, Prometheus, and the controller. The second inspects the held stage and waits for the bounded failure path. See [the local cluster guide](deploy/kind/README.md) for tool versions, evidence locations, and an accelerated Job deadline drill. The full healthy run needs several minutes. At 5% the HTTP gate needs 500 candidate requests per 30 seconds, so the sample driver defaults to 400 requests per second across both cohorts. Resource limits can make that run wait for samples.

## How the controller makes a decision

```mermaid
flowchart LR
  git["GitOps commit"] --> cd["Argo CD"]
  cd --> r["Argo Rollouts"]
  r --> route["Traefik or ALB"]
  route --> o["Orders"]
  o --> pg["Order cell PostgreSQL"]
  w["Fulfillment"] --> pg
  o --> p["Prometheus"]
  p --> g["Release policy"]
  g --> o
  g --> a["Release audit PostgreSQL"]
  a --> j["Inline Analysis Job"]
  j --> r
```

- **Identity.** CI registers the exact GitOps commit and image digests. The cell permits one active application release at a time. A read-only Kubernetes observer binds an inline AnalysisRun to the current Rollout UID, observed generation, stage, and ReplicaSet hashes. A database lease elects one observer per cell. The Job polls a read-only API bound to its Kubernetes Job owner. It exits successfully on a fresh committed pass and fails on a committed failure or its deadline.
- **Business signal.** The runner sends five probes per second per cohort. Each 30-second window counts attempts when they reach their 15-second deadline. The checker compares the accepted and fulfilling revisions and the downstream completion timestamp. A wrong revision or an overdue effect cannot count as a successful probe. Fulfillment releases select explicit worker lanes and use current orders HTTP health as a shared baseline. Live workers still share the live queue.
- **Policy.** Orders HTTP gates require 500 candidate and stable samples, an error rate below 0.5%, a regression margin no greater than 0.3 percentage points, and p95 within 250 ms and 1.25× stable. The business gate requires 100 matured candidate probes and at least 99% completion. An adequately sampled result below 95% fails immediately even when HTTP evidence is missing. Two consecutive breaches of the same threshold fail. Three consecutive passing windows promote from 5% to 25%, then 100%, then stable. Missing samples hold the stage and fail after ten continuous minutes. At 100% the controller takes HTTP-relative checks from the recorded 25% baseline, with a two-hour age limit. Stable probes continue in that stage.
- **Recovery.** Rollouts restores routing to stable. Git converges only after the revert commit is synced and the rollback digest and stable traffic are observed. The order repair endpoint handles accepted but stranded orders, using a stable repair ID. The release ledger retains the window, sample denominators, histogram, reasons, exact revision binding, and audit events.

Public order endpoints are `POST /orders` and `GET /orders/{id}`. Release and audit APIs live under `/v1/releases`. CI, analysis Jobs, probe runners and operators use distinct scoped tokens. The emergency role and operational procedures are documented in the [AWS release runbook](runbooks/aws-release.md).

## Measure and scale

```bash
make bench-cell RATE=15 SECONDS_PER_RUN=30
make bench-control BENCH_TARGETS=128
make drill-recovery
```

The cell benchmark reports offered load, acknowledged requests, and unique downstream completions from an independent SQL query. The control benchmark measures intent inserts and observation-to-decision transaction latency across virtual targets on a real local database. Recovery uses separate disposable order and audit database clusters and replays archived WAL to named restore points.

On AWS, provision isolated cells with independent order databases and prewarm the stable and canary capacity. Use `bench/load.sh` with the same `--start-at` for concurrent drivers, an immutable cell list, and a distinct output manifest for every driver. For example, a small smoke run can use this shape once the URLs are available.

```bash
./bench/load.sh --target "cell-a=$CELL_A_ORDERS_URL" --target "cell-b=$CELL_B_ORDERS_URL" \
  --rate 400 --seconds 1800 --output evidence/run/driver-01.json
make bench-fleet FLEET_ARGS='evidence/run/driver-01.json --cells evidence/run/cells.json --output evidence/run/goodput.json --min-duration 1800'
```

`cells.json` maps cell names to environment variable names containing read-only PostgreSQL URLs. The qualifier uses the actual overlapping offer interval, checks each cohort independently, and returns a failure status when a cell misses the configured thresholds. Use `bench/waves.py` to validate a wave plan first and then sync the explicit Argo destinations. The next wave waits for every current cell to reach `STABLE`. A failed or timed-out cell freezes subsequent waves.

The one-cell AWS **student** profile uses small starting capacity and can be reviewed with Terraform before provisioning. The **qualification** profile increases availability across worker AZs and databases. Cloud delivery includes ECR, signed digests, Kyverno admission checks, and both routing and Git convergence checks. Read the [AWS release runbook](runbooks/aws-release.md), [recovery runbook](runbooks/aws-recovery.md), [scale runbook](runbooks/scale.md), and [verification record](evidence/verification.md) before interpreting the numbers. The 1M and 5M completed-orders/sec figures are future test targets that require live capacity and measured qualification.
