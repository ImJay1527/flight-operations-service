# Quality evaluation (ISO/IEC 25010)

[Documentation guide](README.md) · [Running](running.md) · [Testing](testing.md) · [Operations](operations.md) · [Security](security.md) · [Limitations](limitations.md)

Reliability (fault tolerance) and Security (integrity) are mandatory for group 8 (variant Q0). Performance efficiency
(time behaviour) and Maintainability (modifiability) are our choice: the first because every saga crosses three
services, the second because three people change the services on their own. Each scenario says what happens
(stimulus), what the system must do (response) and how it is measured. The measured values are in the evidence of the
pipeline (artifact `evidence`: `experiment-participant.md`, `experiment-airports.md`, `slo.md`, `canary.txt`).

## Reliability: fault tolerance

| | Q1. A participant stops during a saga | Q2. Airports & Routes unavailable (F3) |
|---|---|---|
| Source and stimulus | Both instances of Aircraft & Maintenance stop while sagas run | Both instances of Airports & Routes stop for 2 minutes |
| Environment | Normal operation | Normal operation |
| Response | The sagas wait and end by themselves when it is back | Queries answer with the last known data, marked as stale; new sagas are refused with `503` |
| Measure | 100% of the accepted sagas end; each flight is reserved exactly once | 100% of the queries answer `200`; no refused saga leaves a flight behind |
| Mechanisms | Saga state in a shared database, durable queues, commands repeated with the same `eventId`, idempotent participants | Circuit breaker, retry, timeout, bulkhead, local copies, read model |
| Evidence | `k8s/experiments.py participant` | `k8s/experiments.py airports` |

## Security: integrity

| | Q3. A changed or foreign token | Q4. A call to `/internal` without being a service |
|---|---|---|
| Source and stimulus | A client changes its token, or uses one of another issuer or audience | A user, or a program inside the cluster, calls `/internal/**` |
| Environment | Normal operation | Normal operation |
| Response | `401`, and nothing changes | Refused, and nothing changes |
| Measure | 100% refused | 100% refused without both the `SERVICE` role and a certificate of our CA |
| Mechanisms | Signature, issuer, audience and expiry checked in every service | Mutual TLS, Client Credentials, role `SERVICE`, no route at the entry |
| Evidence | `KeycloakSecurityTest`, Postman A3 01 | `MutualTlsTest`, Postman A3 01 |

Integrity of the stored data also depends on the append-only event store of Aircraft & Maintenance (who changed what),
and on the encryption of the flights with authentication (AES-SIV): a value changed in the database is detected.

## Performance efficiency: time behaviour

| | Q5. Normal load | Q6. Time of a saga |
|---|---|---|
| Source and stimulus | 30 queries per second to the three services | 2 sagas per second at the same time |
| Environment | 2 instances of each service on one machine | the same |
| Response | Answers come from the read models | Each saga ends, scheduled or compensated |
| Measure | p95 up to 500 ms per service; 99.5% without `5xx` | 95% within 5 s |
| Mechanisms | CQRS, local copies, auto-scaling | Commands sent at once (not at the next check); no HTTP call between T1 and T4 |
| Evidence | `k8s/slo.py` | `k8s/slo.py` |

## Maintainability: modifiability

| | Q7. A faulty version is deployed | Q8. A service changes a message |
|---|---|---|
| Source and stimulus | A developer deploys a version whose answers fail | A colleague changes a reply of T3 or an answer used over HTTP |
| Environment | In production | During development |
| Response | It gets 10% of the requests, is detected and withdrawn without anybody acting | The contract test fails before the change is merged |
| Measure | Back to the old version before it gets 50% of the requests | 0 incompatible changes reach `main` |
| Mechanisms | Canary with automatic analysis (ADR 0021) | Consumer-driven contracts (Pact), pipeline |
| Evidence | `k8s/canary-demo.sh faulty` | `pacts/`, provider tests of the other two services |

## Trade-offs

- **Availability over consistency** ([ADR 0003](decisions/0003-availability-over-consistency.md)): Q2 accepts old data in
  the answers, as long as they say so.
- **Consistency over availability in the saga** ([ADR 0020](decisions/0020-one-saga-database-and-readiness.md)): the
  shared saga database is one more point of failure, accepted so that Q1 holds.
- **Security has a cost in time:** every internal call is encrypted with both certificates checked. Connections are
  reused, so the cost is mostly in the first one.
