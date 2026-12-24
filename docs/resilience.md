# Resilience: every interaction, its failures and its patterns

[Documentation guide](README.md) · [Running](running.md) · [Testing](testing.md) · [Operations](operations.md) · [Security](security.md) · [Limitations](limitations.md)

The interactions of Flight Operations (Assignment 3, WP3). Decisions: [ADR 0006](decisions/0006-resilience-on-remote-calls.md),
[0012](decisions/0012-event-outbox-and-publisher-confirms.md), [0013](decisions/0013-at-least-once-idempotent-consumers.md),
[0016](decisions/0016-resilience4j-airports-routes.md). The values are in `application.properties`.

## Synchronous (HTTP)

| Interaction | Expected failures | Patterns and values | Why |
|---|---|---|---|
| To **Airports & Routes** (route and airports) | service down or slow, one instance restarting | Timeout **800 ms**; retry **4 attempts**, 100/200/400 ms ± 50%; circuit breaker **55% of 18 calls**, open 10 s, 3 trial calls; bulkhead of 10 calls; health check every 3 s; fallback: queries use the last known data (`X-Data-Stale`, within 12 s), new sagas get `503` | Values of group 8 (in bold). Only reads, so retrying is safe. A saga that cannot be checked is better refused than left `PENDING` |
| To **Aircraft & Maintenance** (aircraft and model) | the same | Timeout 2 s; 3 attempts, 100/200 ms with jitter; circuit breaker per instance (3 failures in a row, 10 s to 60 s); fallback: local copy of the aircraft | Called only for an aircraft that is not in the local copy yet. Per instance, so that the other one is used at once |
| **Between instances**, reads (forwarding, reports) | an instance stopped, slow or restarting | Timeout 1.5 s; 3 attempts; circuit breaker per instance; health check every 3 s; fallback: the other copy, or a partial result that says so (`X-Partial-Result`) | Per instance, because only one of them is usually down and the other has the same flights |
| **Between instances**, commands (booking on the owner) | the same | Timeout and circuit breaker, **no retry**; fallback: the backup instance takes the booking | The first attempt may have succeeded: repeating a command could book twice |
| **Between instances**, replication | the target is down for a long time | Transactional outbox, retried every 1 s, on its own threads; full comparison every 60 s | The change must arrive sooner or later, and must not delay the client |
| To **Keycloak** (service tokens, signing keys) | restarting, slow | Token cached until shortly before it expires; keys cached; no retry; the caller answers `503` | The cache covers short failures: a user's token is validated without calling Keycloak |

## Asynchronous (RabbitMQ)

| Interaction | Expected failures | Patterns and values | Why |
|---|---|---|---|
| **Saga commands** (T2, T3 and compensations) | broker down, participant down, command or reply lost | Command stored with the saga state and sent with publisher confirms; sent again with the same `eventId` if no reply comes in 30 s; durable queues | A saga must end, however long a participant is away. No circuit breaker: the queue already separates the two |
| **Saga replies** | duplicated, late, unreadable, this instance stops | One queue shared by the instances; ignored unless `eventId` is the one waited for; 3 attempts (500 ms, 1 s), then `saga.sfo.replies.dlq` | At-least-once delivery needs an idempotent consumer |
| **Steps T1 and T4** (local) | this instance stops in the middle | State in the shared saga database, changed with optimistic locking; any instance resumes it (every 5 s); T1 stuck for 60 s is compensated | T4 comes after the pivot: it is retried until it succeeds |
| **Flight events, sent** | broker down, instance stops after the commit | Transactional outbox, publisher confirms (5 s) | No event of a committed change is lost |
| **Events of the 3 services, received** | duplicated, out of order, unreadable | Idempotent by revision (the newest wins); 3 attempts, then `flight.events.dlq`; the read model is compared every 30 s | An old event must not undo a new one |
| **Cancelled flights** (release of slot and aircraft) | the saga database is down | The message goes back to its queue after 2 s, without a limit | Nothing would announce the cancellation a second time |

## Dead letters

Messages that still fail after the attempts above are kept in a dead-letter queue. How to see and reprocess them:
[operations.md](operations.md#dead-letters-inspect-and-reprocess).

## Failure experiments

`python3 k8s/experiments.py participant` and `python3 k8s/experiments.py airports` (variant F3) run on the deployed
system, check their hypothesis and write what they observed to `evidence/`. Both are steps of the pipeline.

Results of 2026-12-24 ([pipeline run](https://github.com/ImJay1527/flight-operations-service/actions/runs/51498989604), k3s on a GitHub runner, the three real services), with times and trace ids:
[participant](results/experiment-participant.md), [airports](results/experiment-airports.md).

| Experiment | Observed |
|---|---|
| 1. One of the two instances of Aircraft & Maintenance killed | 20 of 20 sagas `SCHEDULED`, the slowest in 4.6 s |
| 1. No instance of Aircraft & Maintenance for 40 s | 5 of 5 sagas waited in `AWAITING_T3` and ended by themselves, 57 s after it was started again; each flight reserved exactly once |
| 2. No instance of Airports & Routes for 2 minutes | 79 of 79 queries `200`, first seen marked as stale after 14 s; 76 of 76 new sagas refused with `503`, no flight left behind; back to normal 34 s after it was started again |

The alert `CircuitBreakerOpen` needs one minute of open circuit, which needs 18 calls first. In this run it was still
pending when the outage ended; in [another one](https://github.com/ImJay1527/flight-operations-service/actions/runs/51495055859) it fired.

### What the experiments found

The first runs did not confirm the hypotheses. Each cause was corrected and the experiment repeated:

| Observed | Cause | Correction |
|---|---|---|
| Queries marked as stale only after 18 s (limit: 15 s) | An instance is only considered down after 3 failed health checks, made every 5 s | Health checks every 3 s |
| `CircuitBreakerOpen` never fired | Resilience4j moved the circuit to half-open by itself every 10 s, so it was never open for a minute | It stays open until a call or a health check succeeds ([ADR 0016](decisions/0016-resilience4j-airports-routes.md)) |
| New sagas refused with `503` while Aircraft & Maintenance was down | A pod just added by the auto-scaler did not have the local copy of the aircraft | A new instance takes over the copies of its peers ([ADR 0014](decisions/0014-local-copies-of-other-services-data.md)) |

A check of the deployed system also failed once because both replicas of Airports & Routes had filled their empty database at
the same moment, so each airport existed twice and T2 refused every command. `k8s/deploy.sh` now starts one replica first.

While looking for the last one of the table we also found that removed pods stopped at once. They now finish their requests
(`preStop`, graceful shutdown): in later runs the auto-scaler removed pods during experiment 2 and no query failed.
