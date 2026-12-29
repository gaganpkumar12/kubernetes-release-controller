# Healthy GitOps rollout on a small Mac

Use Docker Desktop with Linux containers, Java 21 (including javac), Maven, Helm, kubectl, Git, curl, jq, OpenSSL, uuidgen and Python 3.9+. Run from the repository root. Keep the Mac awake and run one build at a time. Leave other projects and Docker settings intact.

See the [measured result and earlier rollback](../evidence/compact/README.md). The successful run used `scripts/compact-rollout.sh good` on the warmed cluster after the earlier release converged. The combined command includes a separate preflight. A cold run can take longer, particularly during image pulls or concurrent builds.

## Run

~~~bash
make test-compact
make rollout-compact
~~~

The lab creates a privileged single-node K3s container with a private kubeconfig. Only the API and application NodePort bind to dynamic loopback ports. The lab uses the kind environment values and a kind-prefixed context for compatibility with the existing shell harness. The Kubernetes distribution is K3s. The default node is release-controller-compact-control-plane.

For separate steps run the following commands in order. Run the pilot with the stable application before starting a candidate. A second run of `good` starts another release.

~~~bash
scripts/compact-rollout.sh up
scripts/compact-rollout.sh pilot
scripts/compact-rollout.sh good
~~~

The pilot sends real POSTs to the stable route for 12 seconds at 50/s and then 35 seconds at 395/s. It records the driver reports in the private lab directory. The combined command checks for at least 350 HTTP 200s/s in the second pilot. At a 5% weight, 500 candidate observations per 30 seconds need an average of 333.3 routed orders/s in expectation. Leave additional headroom for scrape timing, dropped offers and variation. The pilot is outside the rollout and can never promote a release.

## What changes

- Use one K3s node, one Orders pod per revision, one worker and one control plane. Keep Argo CD's application controller, repository server and Redis. Skip Grafana and unused ApplicationSet and notification controllers. Preserve Prometheus, Traefik, Argo Rollouts and the analysis Jobs.
- Package the checkout's Java artifacts before traffic starts. The healthy candidate has a distinct image identity and the same Orders code as stable, as in the original healthy drill. This tests the promotion mechanism with a known-good build.
- Use small JVM heaps, Serial GC, first-tier compilation, bounded Tomcat threads and smaller connection pools. Use a 48 MiB PostgreSQL buffer cache on a local persistent volume. Keep synchronous commits, WAL and fsync. Where supported, reclaim inactive file cache from the lab node's private cgroup after image pulls.
- Precompile the Java driver. Run it in a short-lived container sharing the node network, sending requests to Traefik’s ClusterIP. This avoids a round trip through Docker Desktop’s host port mapping on every order. Retain the correlation headers and five fields needed for router accounting. Buffer the access log without sampling.
- Offer 395, 340 and 85 requests/s at the three weights with at most 22 requests in flight. This holds the expected candidate volume at 85/s across 25% and 100%. The driver reports offers, pre-dispatch drops, HTTP outcomes and client latency separately. A dispatch floor stops the driver after two ten-second periods below 22% admission. This never changes the release controller's policy. If the client stops, inspect the live release before retrying or remove the dedicated node.
- Resync the same Git commit at 25%, reject a stale stage-5 Job and restart both controllers. At 100%, the standard policy uses the recorded stable HTTP measurement from the passing 25% window. Business probes continue for both revisions.

## If a stage stalls

- If the pilot stops, keep the stable deployment running. Wait for unrelated builds to finish, then repeat the pilot. On the tested Mac, running the client in the node network and limiting it to 22 in-flight requests was enough once the machine settled.
- Check `vm_stat 1` on macOS for sustained swap activity. If even API reads time out, let the lab settle. The snapshot reader retries transient failures up to three times. A stopped driver cannot resume a release by rerunning `good`.
- Check `current-release.json` and `final-audit.json`. A stale, missing or undersampled window must wait. If the controller rejects a candidate, preserve the evidence and verify the stable route. For a fresh disposable lab, run `make compact-down` before starting over. Avoid a forced promotion.

## Inspect and tear down

~~~bash
lab=".kind/${KIND_NAME:-release-controller-compact}"
kubectl --kubeconfig="$lab/kubeconfig" -n release-system get rollout,analysisrun,pods
ls "$lab/evidence"
make compact-down
~~~

Choose the desired good-<release UUID> directory under evidence. Run `python3 bench/promotion.py "$directory"` on the saved artifacts. For full Java evaluator replay use `mvn -B -pl control-plane -Dtest=PolicyReplayTest -DreplayAudit="$PWD/$directory/promoted-audit.json" test` with a relative directory name. Check each load manifest, router comparison and database snapshot separately. A passing controller decision alone cannot prove that every offered request reached the service.

The down command removes the dedicated node with its local databases and anonymous volumes. It leaves unrelated containers, local images and evidence intact. Keep the entire .kind folder private. It includes credentials, kubeconfig, Git fixtures and diagnostic snapshots. Only export reviewed fields.
