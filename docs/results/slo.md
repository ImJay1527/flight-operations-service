# SLOs under load, 2026-12-24 03:23 UTC

30 queries/s and 2 sagas/s for 60 s; measured with Prometheus over 75s.

| Service | SLI | SLO | Measured | |
|---|---|---|---|---|
| flight-operations-service | Availability (answers that are not 5xx) | >= 99.50% | 100.00% | met |
| flight-operations-service | Latency, p95 | <= 0.500 s | 0.132 s | met |
| flight-operations-service | SFO sagas finished within 5 s | >= 95.0% | 100.0% | met |
| aircraft-maintenance-service | Availability (answers that are not 5xx) | >= 99.50% | 100.00% | met |
| aircraft-maintenance-service | Latency, p95 | <= 0.500 s | 0.047 s | met |
| airports-routes-service | Availability (answers that are not 5xx) | >= 99.50% | 100.00% | met |
| airports-routes-service | Latency, p95 | <= 0.500 s | 0.050 s | met |

## k6

```
█ TOTAL RESULTS 

    checks_total.......: 1922    31.915899/s
    checks_succeeded...: 100.00% 1922 out of 1922
    checks_failed......: 0.00%   0 out of 1922

    ✓ query 200
    ✓ saga 202

    HTTP
    http_req_duration..............: avg=35.76ms med=14.73ms p(95)=130.14ms p(99)=362.46ms max=833.6ms 
      { expected_response:true }...: avg=35.76ms med=14.73ms p(95)=130.14ms p(99)=362.46ms max=833.6ms 
    http_req_failed................: 0.00%  0 out of 1923
    http_reqs......................: 1923   31.932504/s

    EXECUTION
    iteration_duration.............: avg=36.43ms med=15ms    p(95)=131.5ms  p(99)=369.92ms max=973.93ms
    iterations.....................: 1922   31.915899/s
    vus............................: 0      min=0         max=15
    vus_max........................: 25     min=25        max=25

    NETWORK
    data_received..................: 2.4 MB 40 kB/s
    data_sent......................: 180 kB 3.0 kB/s
```
