# Local Kubernetes verification

All three workload charts, the GitOps chart, and the observability chart passed Helm lint. The workload charts rendered both kind and ALB configurations. Server-side dry-run on Kubernetes 1.37.0 accepted the local Rollouts, AnalysisTemplates, services, PDBs, Traefik routing resources, Deployment, and scoped watcher RBAC.

The disposable node started Argo Rollouts 1.10.2, Argo CD 3.6.6, Traefik 3.8.1, Prometheus, Grafana, and PostgreSQL. Git successfully resolved a test repository over the in-cluster HTTP service. The five Spring Boot images for stable orders, healthy candidate, sandbox fault, fulfillment, and the control plane imported successfully.

The initial attempt stopped before its first AnalysisRun. The Kubernetes scheduler and controller manager repeatedly lost their leader leases when API calls timed out. The Git fixture deployment's desired generation advanced to 3 while its observed generation stayed at 1, blocking deployment of the release baseline. The [control-plane snapshot](before-restart.txt) records the condition.

After one restart of the isolated kind node, the Git fixture temporarily reached observed generation 3 and the Argo CD applications installed. The scheduler then returned to CrashLoopBackOff, the controller manager restarted again, and both CoreDNS pods remained unready. A subsequent snapshot reported them ready again with Argo CD applications created and their sync status empty. Live promotion, hold, and semantic rollback remain unverified. See the [restart snapshot](after-restart.txt) and [recurrence snapshot](recurrence.txt).

The dedicated experiment cluster and its node were deleted. See the [teardown result](teardown.txt).
