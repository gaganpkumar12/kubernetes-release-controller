# Network drill · verified recovery

Each row required two failed probes, a firing Prometheus alert, three healthy probes, a completed order and one fulfillment record before the alert cleared.

Times of day are UTC on the observer. Durations are milliseconds on the Linux client. Detection starts at injection. Route and order durations start at repair.

| Trial | Fault | Detect ms | Alert firing | Route ms | Order ms | Order verified | Alert clear |
|---:|---|---:|---|---:|---:|---|---|
| 1 | dns | 2201.9 | 04:38:32.760733 | 438.3 | 1050.0 | 04:38:33.834449 | 04:38:34.686124 |
| 2 | connections | 393.2 | 04:38:37.093270 | 412.2 | 1590.7 | 04:38:38.709348 | 04:38:39.683693 |
| 3 | loss | 1397.9 | 04:38:43.173416 | 419.3 | 688.7 | 04:38:43.877807 | 04:38:44.789731 |
| 4 | endpoints | 394.1 | 04:38:47.404880 | 609.3 | 1187.5 | 04:38:48.611692 | 04:38:49.594309 |
| 5 | dns | 2189.4 | 04:38:53.587952 | 431.1 | 797.2 | 04:38:54.403131 | 04:38:55.346491 |
| 6 | connections | 397.2 | 04:38:57.767618 | 406.9 | 1628.7 | 04:38:59.465755 | 04:39:00.724179 |
| 7 | loss | 1418.4 | 04:39:04.263562 | 424.9 | 855.0 | 04:39:05.139924 | 04:39:06.309652 |
| 8 | endpoints | 385.7 | 04:39:09.171413 | 616.6 | 1231.0 | 04:39:10.424249 | 04:39:11.610978 |
| 9 | dns | 2191.9 | 04:39:15.858824 | 434.8 | 1062.3 | 04:39:16.947198 | 04:39:18.113363 |
| 10 | connections | 393.9 | 04:39:20.647612 | 409.4 | 954.3 | 04:39:21.617057 | 04:39:22.821844 |
| 11 | loss | 1400.9 | 04:39:26.380570 | 425.2 | 1050.8 | 04:39:27.463272 | 04:39:28.662409 |
| 12 | endpoints | 397.0 | 04:39:31.349095 | 611.9 | 1258.4 | 04:39:32.628351 | 04:39:33.776783 |
