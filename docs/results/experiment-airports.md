# Experiment 2 (F3): Airports & Routes completely unavailable for 2 minutes

2026-12-24, times in UTC. Both instances of Airports & Routes are stopped.

**Hypothesis.** The queries of Flight Operations go on answering `200` with the last known data, marked `X-Data-Stale`; new SFO sagas are refused with `503` and leave no flight behind; when the service is back, both return to normal without anybody doing anything.

## Steady state

- `03:27:14` Flight Operations: flightops-0 ready, flightops-1 ready, flightops-2 ready
- PASS: 5 sagas end SCHEDULED (median 0.52 s)
- PASS: queries answer 200 and are not marked

## Fault: 0 instances for 120 s

- `03:27:18` both instances stopped
- `03:27:22` query 200, X-Data-Stale: None; new saga 503, Retry-After: 10
- `03:27:22` Flight Operations: flightops-0 ready, flightops-1 ready, flightops-2 leaving
- `03:27:32` query 200, X-Data-Stale: airports-routes-service (since 2026-12-24T03:27:16.319613179Z); new saga 503, Retry-After: 10
- `03:27:35` Flight Operations: flightops-0 ready, flightops-1 ready
- `03:29:13` circuit breaker in Prometheus: 1 closed, 1 open
- `03:29:13` alerts: CircuitBreakerOpen pending
- `03:29:19` instances started again
- `03:29:47` query 200, X-Data-Stale: None; new saga 503, Retry-After: 10
- `03:29:52` query 200, X-Data-Stale: None; new saga 202

## Result

- PASS: every query during the outage answers 200 (79 queries)
- PASS: marked as stale (after the first 15 s, the time to notice) (first mark after 14 s)
- PASS: every new saga is refused with 503 (76 attempts)
- PASS: no refused saga leaves a flight behind (flights in the answers: [16])
- PASS: back to normal by itself (34 s after starting it)
- PASS: the sagas accepted afterwards end (SCHEDULED)

| Saga | Trace | Flight | State | Time |
|---|---|---|---|---|
| `5f2353fb-61b6-4701-a2e5-2a4015a9cf35` | `c968eacc24b027b506a3fa5361ec03a8` | a94c3a75-fc9e-4d0d-97dc-ab13fe6c33b8 | SCHEDULED | 0.5 s |

