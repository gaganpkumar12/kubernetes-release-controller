# GitOps route ownership

With TraefikService in the Argo CD Application, a forced sync changed the loaded route from 95/5 to 100/0 during an active 5% AnalysisRun. Rollouts still reported a desired 5% candidate weight. An ignore rule for the entire backend list reproduced the reset. [First forced sync](original-after-sync-route.json) · [Rollouts status](original-after-sync-rollout.json) · [Whole-list retry](list-ignore-after-sync.json)

The fresh-cluster retest moved TraefikService creation into the kind bootstrap. Argo CD sync now applies the IngressRoute and workload resources. The same TraefikService version, live 95/5 weights, rollout generation, and AnalysisRun UID survived a forced sync and restarts of Argo Rollouts and the Spring control plane. The release continued waiting for samples. [Before and after readbacks](fixed-route-timeline.json)

```bash
KIND_GRAFANA_ENABLED=false KIND_CHECK_ROUTE_OWNERSHIP=true \
  KIND_LOW_DEADLINE_SECONDS=180 make demo-low-samples
```

The Job reached its configured 180-second deadline and Kubernetes recorded `DeadlineExceeded`. Rollouts returned the route to 100% stable. After the candidate commit was reverted and synced twice, the release ledger reported `CONVERGED` and the loaded route remained at 100% stable. The full ownership drill exited successfully. [Deadline Job](deadline-job.json) · [Converged release](converged-release.json) · [Loaded route](converged-routes.json)

A stable-only capacity check on the final cluster acknowledged 8,478 of 14,000 offers at 400 requests per second. Prometheus estimated stable p95 at 798 ms in the final 30-second window. The cluster did not supply the HTTP evidence needed to repeat healthy promotion under the standard thresholds. [Fresh load result](final-stable-load.json) · [Server latency](final-stable-server-p95.json) · [Server samples](final-stable-server-attempts.json)
