# Glossary

[Documentation guide](README.md)

Terms as they are used in this documentation and in the code: first the domain (what the service manages, as in
the [logical view](c4-model.md#logical-view-uml)), then the architecture.

## Domain

| Term | Meaning |
|---|---|
| **Scheduled flight** (`ScheduledFlight`) | An aircraft assigned to a route for a departure and an arrival time (US212). Identified by its flight number, a UUID. The only business entity of the service |
| **Flight status** (`FlightStatus`) | `PENDING` while its saga runs, then `SCHEDULED` or `REJECTED`; `SCHEDULED` at once when booked with API v2; `CANCELED` by a cancel command; `COMPLETED` by a complete command, allowed only after departure. Cancelled flights count in no report |
| **Overlap check** | A booking is refused (`409`) if the aircraft already has a scheduled flight that overlaps the new one's departure-to-arrival window widened by 30 minutes on each side (turnaround buffer) |
| **Aircraft booking lock** (`AircraftBookingLock`) | One row per aircraft, locked during a booking so that two bookings of the same aircraft cannot pass the overlap check together |
| **Departures board** | The non-cancelled flights leaving an airport within the next N hours (default 24), for backoffice operators |
| **Aircraft utilization** (US223) | Per aircraft: number of flights and flight hours, in total and per month |
| **Fuel efficiency** (US227) | Per aircraft and per route: distance flown and fuel used, and kilometres per litre. The fuel burn rate of a flight is the model's fuel capacity divided by its maximum range, stored on the flight when it is booked |
| **Aircraft data** (`AircraftInfo`) | What Aircraft & Maintenance says about an aircraft: registration, model, status (only `AVAILABLE` can be booked), maximum range, fuel capacity and active capacity (seats in use). Not stored as such: kept in the local copy |
| **Route data** (`RouteInfo`) | What Airports & Routes says about a route: status (only `ACTIVE` can be booked), distance, origin and destination airports, minimum range and minimum capacity required |
| **Airport data** (`AirportInfo`) | What Airports & Routes says about an airport: status (only `OPERATIONAL` can be used) and the aircraft models it is certified for |
| **Booking rules** | A booking needs an active route with both airports operational and certified for the aircraft's model, an available aircraft whose maximum range covers the route's distance and whose active capacity meets the route's minimum, and no overlap |
| **Departure slot** | The right to depart from an airport in a given hour (UTC). Limited per airport; reserved in Airports & Routes (T2) |
| **Turnaround** | Time on the ground between two flights of an aircraft: 30 minutes checked in T1, 38 (30 + G) in T3 |
| **Rule R2** | The variant of group 8: the longest runway of both airports must have the length that the aircraft model needs |
| **System user** (`SystemUser`) | A person who signs in without Keycloak (development, tests), with a BCrypt password hash and a list of roles (ATCC, BACKOFFICE_OPERATOR, MAINTENANCE_TECHNICIAN, MAINTENANCE_SUPERVISOR, ADMIN) |
| **Flight document** (`FlightDocument`) | A flight in the read database (MongoDB collection `flights`), shaped for the queries |
| **Aircraft and route statistics** (`AircraftStatsDocument`, `RouteStatsDocument`) | The utilization and fuel-efficiency reports, stored already computed in the read database (`aircraft_stats`, `route_stats`) |

## Assignment 3

| Term | Meaning |
|---|---|
| **Saga** | A sequence of local transactions in several services. If one is refused, the earlier ones are undone by compensations ([saga.md](saga.md)) |
| **SFO saga** | "Schedule Flight Operation": T1 flight `PENDING`, T2 departure slot, T3 aircraft, T4 flight `SCHEDULED` |
| **Orchestrator** (`SfoOrchestrator`) | The part that sends each command of the saga, waits for its reply and decides the next step. Every instance runs one, over a shared saga database |
| **Compensation** | A new transaction that undoes an earlier step, e.g. `ReleaseSlot` |
| **Compensable, pivot, retriable** | A step that can be undone (T1, T2); the step that decides the outcome (T3); a step that cannot be refused and is repeated until it succeeds (T4) |
| **Semantic lock** | The state `PENDING`, which already occupies the aircraft although the saga has not ended |
| **Idempotent consumer** | A consumer for which a repeated message, recognised by its `eventId` or `sagaId`, changes nothing |
| **Circuit breaker** | Stops the calls to a service that keeps failing: closed, open, then half-open to try again ([resilience.md](resilience.md)) |
| **Stale data** | Data from the local copies while its service is unavailable, marked with `X-Data-Stale` |
| **Canary** | A new version that first gets 10% of the requests, and is promoted or rolled back by its error rate and p95 ([ADR 0021](decisions/0021-canary-with-the-statefulset-and-traefik.md)) |
| **Consumer contract (Pact)** | What a consumer expects of a provider, written by the consumer's tests and checked by the provider's |
| **SLI, SLO** | A measured indicator of the service, and the value it should keep ([slo.md](slo.md)) |
| **Keycloak** | The identity provider: users, roles and tokens of the three services |
| **Mutual TLS** | Both sides of a connection show a certificate; required on `/internal/**` |

## Architecture

| Term | Meaning |
|---|---|
| **Instance** | One running process of the Flight Operations API, with its own databases. Named `instance1` .. `instance3` (local, Docker Compose) or `flightops-0` .. `flightops-4` (Kubernetes) |
| **Command instance** | An instance that is a cluster member: holds flights and takes commands. All instances are command instances unless started as query instances |
| **Query instance** | An optional instance with the `query` profile: read database only, not a member, refuses commands with `405` ([ADR 0015](decisions/0015-query-instances.md)) |
| **Cluster** | The set of command instances. Known from a fixed list (`flightops.cluster`, `CLUSTER`) or by DNS on Kubernetes |
| **Owner** | The first instance of an aircraft's ranking: where its bookings are made ([ADR 0001](decisions/0001-shard-flights-by-aircraft.md)) |
| **Backup** | The second instance of the ranking: holds a copy of every flight of the aircraft and takes its bookings when the owner is unreachable |
| **Holder** | The owner or the backup of an aircraft |
| **Rendezvous hashing** | Highest-random-weight hashing: each instance scores `SHA-256(instance name + registration)`; the highest score is the owner. Every instance computes the same ranking without coordination |
| **Replication factor** | Number of holders per aircraft (`REPLICATION_FACTOR`, default 2) |
| **Revision** | A counter on each flight that grows with every change; the copy with the higher revision wins |
| **Replication outbox** (`ReplicationTask`) | Table `replication_outbox`: "send flight F to instance B", saved in the change's transaction ([ADR 0002](decisions/0002-two-copies-of-every-flight.md)) |
| **Catch-up (anti-entropy)** | Each instance fetching from its peers the flights it should hold: at startup, before it reports ready, and every 60 s |
| **Hand-off** | After instances join or leave, sending flights an instance no longer holds to their new holders, then deleting its own copy |
| **Forwarding** | An instance asking its peers (`/internal/**`) for data it does not hold |
| **Write side / write model** | PostgreSQL per instance; changed only by commands; the source of truth |
| **Read side / read model** | MongoDB per instance with every flight of the cluster and precomputed reports; answers the queries ([ADR 0009](decisions/0009-cqrs-separate-read-database.md)) |
| **Projection** | Applying a change to the read model (`readmodel.ReadModelProjection`) |
| **Read model sync** | Rebuilding the read model from every instance's write side (`readmodel.ReadModelSync`): at startup, every 30 s, after a peer recovers |
| **Read model state** | `READY` (used for queries), `BUILDING`, `STALE: <reason>` or `DISABLED`; anything but `READY` takes the fallback path |
| **Fallback path** | A query answered by the write side, as in Assignment 1 ([ADR 0010](decisions/0010-read-model-fallback.md)) |
| **Event outbox** (`OutboxMessage`) | Table `event_outbox`: an event saved in the change's transaction, deleted once the broker confirms it ([ADR 0012](decisions/0012-event-outbox-and-publisher-confirms.md)) |
| **Event relay** | `messaging.EventRelay`: the thread that publishes the outbox rows and waits for the publisher confirms |
| **Publisher confirm** | RabbitMQ's acknowledgement to the publisher that a message has been accepted |
| **Routing key** | The event type in `<entity>.<what happened>` form, e.g. `flight.completed`; queues bind to patterns such as `flight.#` |
| **Dead-letter queue (DLQ)** | `flight.events.dlq`: messages that failed 3 times, expired or overflowed ([ADR 0013](decisions/0013-at-least-once-idempotent-consumers.md)) |
| **Local copy** (`AircraftCopy`, `RouteCopy`, `AirportCopy`) | Tables `aircraft_copy`, `route_copy`, `airport_copy`: the other services' data a booking needs, fed by their events ([ADR 0014](decisions/0014-local-copies-of-other-services-data.md)) |
| **Stub mode** | `stub` profile: built-in aircraft and route data, so the service runs without the other two services |
| **Service token** | A JWT with role `SERVICE`, from Keycloak (Client Credentials) or, without it, made by the service for 5 minutes; carried by every call between instances and services |
| **AP** | Available and partition-tolerant (CAP): the system keeps answering during a partition and converges afterwards ([ADR 0003](decisions/0003-availability-over-consistency.md)) |
