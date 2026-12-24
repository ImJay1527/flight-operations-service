# 0020. One saga database for all instances, and a readiness that includes the broker

- Status: Accepted
- Date: 2026-12-24
- Requirement: Assignment 3, WP1 a and c (saga state shared by the replicas), WP2 (readiness reflects the database and
  the message broker)

## Context

Two rules of the earlier assignments meet new requirements:

- every instance has its own database ([0005](0005-database-per-instance.md)), but a saga must be resumed by **any**
  instance when the one that started it stops;
- an instance keeps answering while the broker is down ([0012](0012-event-outbox-and-publisher-confirms.md)), but
  Assignment 3 asks for a readiness that reflects the broker.

## Decision

- **The saga store is one PostgreSQL shared by the instances** (`SAGA_DB_URL`). It holds only the state of the sagas,
  their history and the command each one has to send. Flights stay in each instance's own database.
- Two instances never advance the same saga at the same time: every change is conditional on the version read.
- **On Kubernetes, readiness = started + own database + broker.** Liveness ignores both: restarting the instance would
  not bring them back.
- The probe gives up after 30 s, so a broker that restarts does not take the API away.
- The instances check each other on `/actuator/health/serving`, which leaves the broker out: with it down they still
  answer one another (replication, queries).

## Alternatives considered

- **Sagas in each instance's database, replicated like the flights.** Replication is asynchronous (last revision wins):
  two instances could take different decisions about the same saga.
- **One database for everything.** Simpler, but gives up the isolation and the availability of Assignments 1 and 2.
- **Readiness without the broker.** The API would stay available in a long broker outage, as in Assignment 2, but the
  statement requires it, and no saga could start anyway.

## Consequences

- The saga database is a single point of failure for **new sagas**: without it they are refused with `503`. Queries,
  estimates and API v2 do not use it.
- In a broker outage of more than 30 s no instance receives requests. The data is not affected, and the events wait in
  the outbox.

## Evidence

`SfoOrchestratorTest` (concurrent changes, resuming), `SagaIntegrationTest`, `KubernetesProbesTest`.
