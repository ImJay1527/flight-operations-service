# 0016. Resilience4j on the calls to Airports & Routes, and what happens while it is down

- Status: Accepted (replaces [0006](0006-resilience-on-remote-calls.md) for this service only)
- Date: 2026-12-23
- Requirement: Assignment 3, WP3 (resilience patterns, group values of Table 1, graceful degradation)

## Context

Since Assignment 1, every remote call has our own retry and a circuit breaker per instance, which opens after 3
failures in a row. Assignment 3 fixes the values for the calls from Flight Operations to Airports & Routes, and
expresses the circuit breaker as a failure rate over a window of calls, which ours cannot do. It also asks that, while
that service is down, queries keep answering with data marked as stale and new SFO sagas are refused.

## Decision

The calls go through Resilience4j (`resilience.AirportsRoutesGuard`): bulkhead ( retry ( circuit breaker ( request ))).

| Pattern | Value | From |
|---|---|---|
| Retry | 4 attempts | group: 2 + (8 mod 3) |
| Circuit breaker, failure rate | 55% | group: 40 + 5 x (8 mod 5) |
| Circuit breaker, window | 18 calls | group: 10 + 8 |
| Timeout | 800 ms per attempt | group: 800 + 50 x (8 mod 4) |
| Backoff | 100, 200, 400 ms, each ± 50% | chosen: a restarting pod is not hit by every replica at once |
| Minimum calls before judging | 18 | chosen: the rate is only judged on a full window |
| Time open, then trial calls | 10 s, 3 calls | chosen: the same 10 s sent in `Retry-After` |
| Bulkhead | 10 calls at a time, no queue | chosen: this service cannot take all the request threads |

- With 18 calls, 55% means that **10 failures open the circuit** (9 are 50%).
- Every attempt is one call in the window, on the next instance (round-robin, healthy ones first).
- A `4xx` or `501` is an answer: it is not retried and does not count as a failure.
- **Commands:** before T1, the orchestrator asks Airports & Routes for the route. If the service does not answer, the
  saga is refused with `503` and `Retry-After`, and no `PENDING` flight is created.
- **Queries:** answered from the read model with `X-Data-Stale: airports-routes-service` and `X-Data-Stale-Since`.
  The service counts as unavailable when the circuit is open or no instance passes the health check of every 3 s.
- **The circuit stays open** until, after the 10 s, a call tries again or the health checks pass. Resilience4j can also
  move to half-open by itself, but then the circuit is never open for a whole minute and the alert never fires.

## Alternatives considered

- **Keep our own circuit breaker with the new numbers.** It counts failures in a row, not a rate over a window.
- **One circuit breaker per instance.** A retry already moves to another instance; the case to detect is the service
  as a whole not answering.
- **Accept the saga and let the T2 command wait in the queue.** It would finish later, but the flight would stay
  `PENDING`, holding the aircraft, for as long as the service is down. The statement asks for a refusal.
- **Decide only from the circuit breaker's state.** Calls are rare, because the local copies answer
  ([0014](0014-local-copies-of-other-services-data.md)), so the circuit could stay closed long after the service stopped.

## Consequences

- Starting a saga costs one HTTP call. From T1 on there is none: T2 and T3 use the broker.
- In the worst case (every attempt times out) a refusal takes about 4 s; with the circuit open it is immediate.
- The 800 ms apply separately to connecting and to waiting for data, so one attempt can take longer than 800 ms in all.
- Calls between instances and to Aircraft & Maintenance keep the mechanism of ADR 0006.
- The state of the circuit is the metric `resilience4j_circuitbreaker_state`, used by the shared alert.

## Evidence

`AirportsRoutesGuardTest` (values, 4 attempts, 10 of 18 opens, 9 of 18 does not), `StaleDataHeadersTest`,
`SfoOrchestratorTest` (no saga starts while the service is unavailable).
