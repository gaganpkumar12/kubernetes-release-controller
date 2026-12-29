# Linux networking failure injection on an 8 GB Mac

This is a single-node Kubernetes drill for the Orders → PostgreSQL → Fulfillment path. One disposable client checks the Orders Service, one fault at a time. Run it separately from the full GitOps rollout. It exercises network detection and recovery independently of canary promotion.

## Run it

Use a local Docker daemon with Linux containers, kubectl, Maven, a Java 21 JDK and Python 3.9 or later. Run from the checkout root. The default K3s path needs access to its system images on a cold node. To use a cached kind node, also install kind and use the second command instead of the first.

~~~bash
make drill-network
NETWORK_ENGINE=kind make drill-network
~~~

Both paths package Orders and Fulfillment. The script reuses compact images with identical application JARs. A new build can need access to Docker Hub and Alpine packages. When the app images are already prepared, `KIND_BUILD_IMAGES=false` skips Maven and the application image comparison. The client still builds from its pinned Python base. The kind path can run from local images and build cache when `kindest/node:v1.37.0`, PostgreSQL 18.2 Alpine, both application runtimes and the client dependencies are available locally.

The script prints a random lab name and creates its own kubeconfig under `.kind/<lab-name>/`. Do not publish this folder. Only the test client has NET_ADMIN among the application pods. It has a private network namespace, no host networking, no mounted service account token and a read-only root filesystem. The host runs kubectl against the dedicated loopback API. Only the fixture Service selector changes. Neither the Docker VM's shared network settings nor macOS DNS are changed.

## Interpret the alarms

| Fault | Expected client symptom | Independent check | Repair |
| --- | --- | --- | --- |
| DNS outage | Name lookup fails twice for the real Orders FQDN | UDP/TCP port 53 drop counters toward cluster DNS and a successful request by Service IP | Remove only the temporary DNS rules |
| Connection exhaustion | Two new connections fail with EMFILE | The probe lowered its own descriptor limit to 16 and held established TCP sockets. A second process in the same pod still reaches Orders | Close the held sockets and restore the prior soft limit |
| Packet loss | Two TCP connection timeouts | Linux drops all client TCP packets to the Orders ClusterIP on 8080. DNS resolves, the drop counter increments and direct pod HTTP succeeds | Delete the exact packet filter rule |
| Service endpoint loss | Two connection refusals | The test selector matches no pods. EndpointSlice ready count reaches zero while DNS and direct pod HTTP still work | Compare and restore the selector, then require one ready endpoint |

The connection test bounds the client process. It leaves node descriptor limits, ephemeral ports, conntrack capacity and server limits alone. The loss test models a complete, destination-specific blackhole. It does not measure random partial loss or general network latency. A different Service proxy that times out on an empty backend instead of refusing connections will fail the strict endpoint signature check.

## Timing boundaries

1. Each trial starts with three successful HTTP readiness checks. A new connection is made per check. The probe aims for 200 ms between starts, with a 600 ms socket timeout. It runs serially and never overlaps requests. The resolver has its own one-second timeout and one attempt.
2. **Detection** runs from the start of the fault action to completion of the second consecutive matching failure. The test checks the diagnosis before repairing. Endpoint patch dispatch and propagation are included. Slow timeouts extend the interval between starts.
3. **Route recovery** starts immediately before repair and ends at the third consecutive successful HTTP 200 response with status UP. Three checks at this cadence take roughly 400 ms even for an immediate fix. A remaining refusal resets the success streak.
4. **Verified order recovery** uses the same repair start and ends after the host observes a ready endpoint, submits a new order, reads COMPLETED through the Service and confirms exactly one PostgreSQL fulfillment artifact. It includes kubectl overhead and polling. This is an upper bound on business recovery.
5. **Injection to healthy** includes detection, diagnostic work and repair. Each interval uses the same monotonic Linux process clock. Wall times are for correlation only. The results are drill timings, not production incident averages or Prometheus alert latencies.

The host automatically repairs only after positive evidence, without an operator delay. A failing trial exits nonzero. Packet rules and resource limits are unwound in cleanup, and the Service selector has a host-side restoration path. The shell removes the dedicated cluster on exit. Abrupt power loss or a forced kill can bypass cleanup. In that case check the printed name and remove only that lab with `KIND_NAME=<lab-name> make compact-down` for K3s, or `kind delete cluster --name <lab-name> --kubeconfig .kind/<lab-name>/kubeconfig` for kind.

## Replay without a cluster

~~~bash
make test-network
python3 scripts/network/report.py evidence/network/trials.json
~~~

The second command also accepts the JSON path printed by a fresh run. It recomputes median, minimum and maximum in milliseconds across three rounds. Inspect the per-probe timestamps, symptoms and controls in the JSON before attributing an outage. For a real incident, start with read-only checks from the [incident runbook](incident-lab.md).

## Observe recovery with Prometheus

Run `NETWORK_ENGINE=kind make drill-network-alerts` to add an isolated Prometheus instance to the disposable lab. The default image is the chart version. Set `PROM_IMAGE` for a compatible cached local image. The monitored fixture used Prometheus 3.13.5. This drill adds monitoring only. The release policy remains unchanged.

The client confirms the fault using the same probes as the base drill. The harness publishes the confirmed fault and waits for Prometheus to show a firing `NetworkRecoveryPending` for that fault. It repairs the route, verifies one freshly completed order and one fulfillment artifact, then clears the fault. The observer checks that the scrape succeeded and that Prometheus has the current detected and verified counters. A failed scrape has its own alert after three seconds. Detection measures the client probe. The time spent waiting for the observer is part of the experiment and external paging is outside its scope.

A successful run prints both the JSON and a generated Markdown timeline. To verify the archived run without a cluster, use the following commands.

~~~sh
make test-network
python3 -m scripts.network.timeline evidence/network/alerts.json
make test-alerts
~~~

The last command requires promtool. During a live run, use the printed lab and namespace names in another shell with `kubectl --kubeconfig .kind/<lab-name>/kubeconfig -n <namespace> port-forward pod/monitor 9090:9090`. Import [the drill dashboard](../deploy/charts/observability/dashboards/network-drill.json) in a local Grafana with a Prometheus data source named by UID `release-prometheus` pointing at that forwarded endpoint. The drill stores no Grafana credentials. Both the endpoint and the time series disappear during teardown.

The normal release dashboard now shows 1-minute and 5-minute means of the sampled 99% fulfillment error-budget burn. An advisory warning requires both means above 6× for 10 seconds, with full five-second sample coverage and a current valid sample. This is a local warning threshold. The underlying probe windows overlap, so the means cannot count unique failed customer orders. The synthetic network incident metrics stay separate from the release SLO.

### Archived monitored run

The [incident timeline](../evidence/network/timeline.md) comes from one complete run with three observations per fault. The following figures are medians in milliseconds.

| Injection | Detect | Repair to healthy route | Repair to verified order |
|---|---:|---:|---:|
| DNS | 2,191.9 | 434.8 | 1,050.0 |
| Process connection exhaustion | 393.9 | 409.4 | 1,590.7 |
| Targeted packet loss | 1,400.9 | 424.9 | 855.0 |
| Missing endpoints | 394.1 | 611.9 | 1,231.0 |

One earlier attempt failed when the endpoint test returned a timeout instead of a refusal. The run was excluded. The completed retry used the same 600 ms socket timeout, required signatures and sample counts. One complete local run cannot estimate production reliability.
