# Measured Linux network failures on an 8 GB Mac

On 28 December 2026, two disposable single-node clusters completed three rounds each of four isolated faults. All **24 recovery orders** reached COMPLETED and produced exactly one PostgreSQL fulfillment artifact each. Both clusters used Docker Desktop on Apple Silicon with a 3.825 GiB Linux VM, Linux 7.0.14-linuxkit and iptables 1.8.13 using nf_tables. No release gate was involved. This is a small incident drill with synthetic orders.

## Final run on kind

The [full trace](trials.json) includes individual probe starts, finishes, error signatures, diagnostic checks and 12 distinct recovery orders. Kubernetes v1.37.0 ran Orders, Fulfillment, PostgreSQL and the client. The exercise took 40.5 seconds after the fixture started. Image preparation, Kubernetes startup and teardown are excluded.

All times are milliseconds. Detection and route recovery show the median and observed range across three trials. Each column is computed independently.

| Fault | Detection | Repair to healthy route | Repair to verified order, median | Injection to healthy route, median |
| --- | ---: | ---: | ---: | ---: |
| DNS traffic blocked | 2,201 (2,187–2,202) | 426 (426–436) | 1,026 | 2,766 |
| Client socket exhaustion | 396 (396–398) | 407 (406–411) | 964 | 1,022 |
| 100% TCP loss to Orders Service | 1,397 (1,397–1,399) | 425 (418–426) | 1,002 | 1,976 |
| Zero ready Service endpoints | 396 (394–399) | 1,090 (1,085–1,101) | 1,648 | 1,603 |

Injection to healthy includes diagnostic time. Repair to verified order starts later, at the repair action, and ends after an independent SQL check. The two intervals have different start and end points.

### What identified the failure

- **DNS** took the longest to detect. The one-second resolver timeout applied twice. The real Service name failed to resolve, the kernel counted four dropped UDP packets per trial and the Service IP still returned a healthy response.
- **Socket exhaustion** produced EMFILE after 13 established connections filled the available slots under a 16-descriptor process limit. Another process in the same pod reached Orders. Limits and sockets were restored after each test.
- **Packet loss** produced two TCP timeouts with two kernel-counted drops per trial. The destination filter affected only TCP to the Service IP on port 8080. DNS and direct pod HTTP stayed healthy.
- **Endpoint removal** left zero ready entries behind a resolvable Service while direct HTTP to its backend still worked. All three trials recorded three more refusals during repair before three consecutive successes. This points to a delay in restoring the Service path. The trace cannot separate API, EndpointSlice and proxy propagation times.

The client starts a fresh request every 200 ms when the preceding request has finished. Detection requires two consecutive matching failures. Recovery requires three consecutive healthy requests. These figures depend on that cadence, timeouts and the controlled fault schedule. They do not estimate production MTTR, alert delivery time or performance under sustained traffic.

## Initial run on K3s

The [first 12 trials](initial-k3s.json) used the same route checks. This earlier version verified the order after each repair but did not time the SQL confirmation. Its measurements are kept separate. The later kind run used cached Kubernetes system images after a fresh K3s node could not resolve the external image registry.

| Fault | Median detection (ms) | Median repair to healthy (ms) |
| --- | ---: | ---: |
| DNS traffic blocked | 2,202 | 433 |
| Client socket exhaustion | 398 | 417 |
| 100% TCP loss to Orders Service | 1,401 | 425 |
| Zero ready Service endpoints | 395 | 1,087 |

## Reproduce

~~~bash
make test-network
python3 scripts/network/report.py evidence/network/trials.json
NETWORK_ENGINE=kind make drill-network
~~~

The [runbook](../../runbooks/network-drill.md) explains prerequisites, scope, timers, failure signatures and cleanup. The offline tests validate both traces, recompute the final summary and reject incomplete streaks, missing counter evidence, mismatched timestamps, duplicate orders and incomplete repairs.
