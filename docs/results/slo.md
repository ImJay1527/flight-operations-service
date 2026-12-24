# SLOs under load, 2026-12-24 07:58 UTC

30 queries/s and 2 sagas/s for 60 s; measured with Prometheus over 75s.

| Service | SLI | SLO | Measured | |
|---|---|---|---|---|
| flight-operations-service | Availability (answers that are not 5xx) | >= 99.50% | 100.00% | met |
| flight-operations-service | Latency, p95 | <= 0.500 s | 0.222 s | met |
| flight-operations-service | SFO sagas finished within 5 s | >= 95.0% | 100.0% | met |
| aircraft-maintenance-service | Availability (answers that are not 5xx) | >= 99.50% | 100.00% | met |
| aircraft-maintenance-service | Latency, p95 | <= 0.500 s | 0.031 s | met |
| airports-routes-service | Availability (answers that are not 5xx) | >= 99.50% | 100.00% | met |
| airports-routes-service | Latency, p95 | <= 0.500 s | 0.033 s | met |

## Warm-up

The same load ran for 161 s before, until the number of instances was final:

- `07:55:38` 2 of 3 instances ready
- `07:56:25` 2 of 4 instances ready
- `07:56:50` 3 of 4 instances ready
- `07:58:15` 4 of 4 instances ready

Latency (p95) during the warm-up, not compared with the SLO: flight-operations-service 0.492 s, aircraft-maintenance-service 0.196 s, airports-routes-service 0.265 s.

## k6

```
█ TOTAL RESULTS 

    checks_total.......: 1921    31.979459/s
    checks_succeeded...: 100.00% 1921 out of 1921
    checks_failed......: 0.00%   0 out of 1921

    ✓ query 200
    ✓ saga 202

    HTTP
    http_req_duration..............: avg=32.78ms med=12.54ms p(95)=149.75ms p(99)=316.95ms max=832.68ms
      { expected_response:true }...: avg=32.78ms med=12.54ms p(95)=149.75ms p(99)=316.95ms max=832.68ms
    http_req_failed................: 0.00%  0 out of 1922
    http_reqs......................: 1922   31.996106/s

    EXECUTION
    iteration_duration.............: avg=33.32ms med=12.86ms p(95)=150.08ms p(99)=317.33ms max=837.33ms
    iterations.....................: 1921   31.979459/s
    vus............................: 0      min=0         max=3 
    vus_max........................: 25     min=25        max=25

    NETWORK
    data_received..................: 6.2 MB 104 kB/s
    data_sent......................: 196 kB 3.3 kB/s
```
