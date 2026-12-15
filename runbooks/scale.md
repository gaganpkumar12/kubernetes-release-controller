# Measure a cell and then a fleet

Keep order goodput and release convergence on separate reports. Goodput counts IDs with a durable effect created during a coordinated offer interval. The control benchmark measures intent and evidence transaction latency without adding order traffic.

## Start with a local reference

1. Run `make bench-cell RATE=15 CELL_BENCH_OUT=evidence/local/baseline` on an idle machine.
2. Repeat with the same rate and duration, changing only `WORKER_POLL_MS`, and use a new output directory. Compare p95 client latency, p99 completion latency, admitted and completed counts, late effects, and backlog. A failed run retains both driver and SQL evidence.
3. Run `make bench-control BENCH_TARGETS=32` and then repeat at 128 and 512 if the lab host has room. These are PostgreSQL transaction measurements with fixture inputs. Deployment convergence is measured from real Rollouts timestamps.

## Qualify an AWS cell

1. From the student profile, record the first limiting resource at low demand. Tune a single variable at a time. Raise load through 1,000 and 10,000 offers per second only after prior runs qualify and capacity is available. Include warm-up, offer, and drain phases in the run manifest.
2. With the same order mix, track JDBC waits and pending pool requests, worker claim and completion latency, RDS write latency, JVM GC, pod start time, pod IP and healthy target capacity, and ALB connections and bytes. Keep stable ready while the full candidate weight is active.
3. Run an independent SQL check with `bench/qualify.py` once the run's deadline has drained. Preserve the complete input manifest, commit, expected release policy, observed route weights, readiness, audit windows, and load driver errors. Compare the level to the achieved goodput, then identify the first threshold crossed.
4. Run the sandbox fault drill separately at a comparable qualified rate. Save the first accepted faulty order, gate failure, route restoration, post-abort workflow evidence, and repair disposition.

## Qualify a fleet

Configure independent order data cells and an immutable client ownership map before the run. Keep that map during retries and rollouts. Start drivers with identical `--start-at` times and record all manifests. Measure the interval shared by all participating drivers. Every cell must independently meet its HTTP, completion, backlog, and consistency gates before the aggregate can qualify. Record the cell that first holds or aborts and check that the next rollout wave never begins.

At each weight use the `benchmark-v1` release policy and the matching benchmark Job deadline. It evaluates safety every 30 seconds and requires 180 consecutive passing windows, sufficient for three 30-minute measurement intervals. Allow a separate ten-minute warm-up. Keep a ten-minute maximum for continuous missing telemetry. The real route timeline establishes the qualified intervals. Use it to pick the driver manifests for each interval.

Before 1M or 5M completed orders/sec, budget overlapping stable and canary pods, ALB capacity, driver capacity, retained orders, database writes and replication, and fault trials. Three 30-minute intervals at each of three weights take 4.5 hours of steady traffic. A qualification result requires live telemetry and independent completion counts across that period. Preserve the latest passing rate and retain failed results when a cost, quota, or correctness boundary stops the ramp.
