# Standard policy capacity attempt in kind

On 12 December 2026, release `f3542cb0-f118-46ae-bf9e-97b3415fc2a1` reached 5% on `standard-v1` with two Orders pods per revision. Traefik loaded stable 95 / candidate 5. An initial API snapshot timed out and stopped the load driver. Traffic resumed against the same release and AnalysisRun `61bf93de-8820-44d7-a1fd-a683b8a2a5d4`. [Release intent](intent.json) · [Loaded route](stage-5-routes.json) · [AnalysisRun](held-analysisruns.json)

| Candidate stage | Offered | Dispatches | Observed by Traefik | Routed to candidate |
| --- | ---: | ---: | ---: | ---: |
| 5% | 117,600 | 15,681 | 15,681 | 784 |

The counts cover both tagged sessions, including setup and recovery. Traefik logged 15,483 responses with HTTP 200 and 198 with HTTP 499. The client received 15,451 successful responses. The gate uses separate per-revision Prometheus windows with a 500-request minimum in each revision. Every recorded candidate window with an HTTP count reported 72–133 attempts. The ledger held at `WAITING_FOR_SAMPLES` and the test stopped at 5%. [Initial client counts](initial-load-5.json) · [Resumed client counts](load-5.json) · [Router counts](router-observed.json) · [Gate audit](held-audit.json)

The workstation was an 8 GB Apple M1 using Docker Desktop. PostgreSQL ran on the host with synchronous commit enabled. At capture, the Docker guest had about 284 MiB in swap. Its one-minute CPU, I/O, and memory pressure readings showed stalls for 77%, 57%, and 19% of wall time, respectively, each measuring periods with at least one runnable or blocked task affected. A stable-only pilot dispatched 12,912 successful requests in 35 seconds. The second pair of Orders pods arrived before the recorded slowdown. [Node pressure](node-pressure.txt) · [Stable-only pilot](stable-only-pilot-load.json)
