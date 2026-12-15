# Local rollout lab

The lab creates an isolated kind cluster and uses an in-cluster Git fixture. It pins Argo Rollouts 1.10.2, Argo CD 3.6.6 and Traefik chart 43.2.0. The PostgreSQL instance has separate local data and release-control databases. Prometheus and Grafana run as cluster-only services.

The single-node lab allows the Kubernetes scheduler and controller manager 60 seconds to renew their leases. This accommodates short API stalls during image imports on a shared workstation. Release policy thresholds and AnalysisRun deadlines use the workload chart settings.

Kind publishes the Traefik application entry point on an available loopback port. The load driver starts after Traefik reports the 5% weight, and its requests use that published port. The control and admin checks use separate Kubernetes port forwards. Before requesting a sync, the harness checks that Argo CD can read the new Git fixture commit. Argo CD compares the same immutable commit that it syncs.

Run `scripts/kind-up.sh` from the repository after starting Docker. The scripts require kind, Helm, kubectl, Git, Python 3, jq, and Java 21 for the load driver. Set `KIND_NAME` to a unique value starting with `release-controller-` to maintain independent fixtures.

Run `scripts/kind-test.sh bad` to expose the faulty candidate at 5%, snapshot the abort, and converge the local Git branch with two forced syncs. Run `scripts/kind-test.sh held` to withhold load and verify a hold followed by fail-closed rollback. Run `scripts/kind-test.sh good` to drive the live load across 5%, 25%, and 100%, force a sync and restart the control plane during the 25% gate. The standard 500-sample threshold at 5% requires about 333 requests/sec on average. If local capacity is insufficient, the stage waits or aborts under the ordinary policy.

The default evidence directory is `.kind/<cluster>/evidence`. Set `KIND_EVIDENCE` to select a destination. The healthy drill sends 400, 135, and 100 requests per second at 5%, 25%, and 100% respectively. It records each stage's load separately. Use `KIND_REQUESTS_PER_SECOND` for one common rate. Use `KIND_STAGE_25_REQUESTS_PER_SECOND` and `KIND_STAGE_100_REQUESTS_PER_SECOND` to override the later stages. A short `KIND_LOW_DEADLINE_SECONDS` exercises the Kubernetes Job deadline independently of the 600-second policy timeout. Set `KIND_TRAFFIC=false` to check business failure precedence without generating HTTP denominator traffic.

On a small workstation, use `KIND_GRAFANA_ENABLED=false make test-rollout-kind` to skip the Grafana pod. Prometheus still supplies the release evidence. The kind JVM heap and Orders connection pool are bounded through the local overlays.

Run `KIND_CHECK_ROUTE_OWNERSHIP=true KIND_LOW_DEADLINE_SECONDS=180 make demo-low-samples` to verify that a forced Git sync and a restart of both controllers preserve the live 95/5 route and its active AnalysisRun. The lab bootstrap creates each TraefikService once. Argo CD manages the IngressRoute, and Rollouts owns the weights on the TraefikService.

Run `scripts/kind-down.sh` with the same `KIND_NAME` and `KIND_STATE` to delete the disposable cluster. The evidence files remain available.
