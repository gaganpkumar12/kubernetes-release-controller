# Live hold and analysis deadline

The healthy candidate received 5% of traffic while the load driver was withheld. The controller recorded `WAITING_FOR_SAMPLES`; Traefik retained the 5% canary weight. [Hold summary](summary.json) · [Gate audit](held-audit.json) · [Observed route](held-routes.json)

The drill set the Kubernetes Job deadline to 130 seconds to exercise the fail-closed path. The Job recorded `DeadlineExceeded`, the AnalysisRun failed, and Traefik returned to 100% stable. The Git revert converged after two forced syncs. The 600-second policy timeout is covered by fixed-clock control tests. [Job and deadline](runtime-abort-jobs.json) · [AnalysisRun](runtime-abort-analysisruns.json) · [Stable route](runtime-abort-routes.json) · [Converged ledger](git-converged-release.json)
