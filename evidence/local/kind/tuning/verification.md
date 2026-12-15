# One change at the same offered rate

The one- and two-replica trials used the same stable image digest, a fixed 150 offers/sec, a 30-second interval, the same order mix and the same Traefik route. Independent PostgreSQL queries counted durable completions during the offer interval and by each order's deadline.

| Orders replicas | Durable completions/sec during offers | Client p95 | Completion p99 |
| --- | ---: | ---: | ---: |
| 1 | 148.4 | 58 ms | 587 ms |
| 2 | 124.7 | 1,652 ms | 4,787 ms |

The one-replica trial missed the strict driver criterion with 32 scheduled offers dropped. The two-replica trial also missed the latency criterion and dropped 721 offers. Adding a replica did not improve this workstation's result. These comparisons measure this local configuration and do not establish a fleet capacity ceiling. [One replica](effects-1.json) · [Two replicas](effects-2.json)
