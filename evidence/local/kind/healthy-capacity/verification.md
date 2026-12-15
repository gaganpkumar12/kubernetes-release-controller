# Healthy candidate under the standard load policy

The expected healthy candidate reached a live AnalysisRun at 5%. The driver offered 400 requests per second for 154 seconds through Traefik's NodePort. Of 61,600 offered requests, 20,690 returned HTTP 200 and 40,778 were dropped before dispatch by the bounded driver. Client p95 was 3,144 ms. [Load manifest](positive-load.json)

The observed canary HTTP windows contained 227, 153, and 288 requests, below the ordinary minimum of 500 in each 30-second window. The controller recorded waits and the canary remained at 5%. The workload showed CPU, memory, and I/O pressure in the Kind VM. These measurements describe the tested configuration and host. [Gate audit](positive-audit.json) · [VM pressure](positive-pressure.txt) · [PostgreSQL sample](positive-pg-pressure.txt)

The operator stopped the unqualified trial, recorded the emergency abort, and restored the last stable Git commit. The release ledger reported `CONVERGED`. A live healthy promotion through 25% and 100% still needs sufficient passing samples. [Operator action](positive-emergency.json) · [Restored release](positive-restored.json)
