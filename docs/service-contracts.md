# Service contracts (AISafe – SIDIS 2026/27)

This is the agreement between the three services. **Change it only after all three owners agree**, then copy the
new version to every repo.

## Services

| Service | Repo | Port (container) | Owns |
|---|---|---|---|
| Aircraft & Maintenance | `aircraft-maintenance-service` | 8081 | aircraft models, aircraft, maintenance templates & records |
| Airports & Routes | `airports-routes-service` | 8082 | airports, runways, certifications, flight routes & route history |
| Flight Operations | `flight-operations-service` | 8083 | scheduled flights, aircraft assignment, utilization, fuel efficiency, **login (users)** |

Each service has its **own database**. No service reads another service's tables. Cross-references are by ID only
(`routeId`, `aircraftRegistration`, `iataCode`).

## Security (all services)

* All requests carry `Authorization: Bearer <JWT>`. Since Assignment 3 the tokens are issued by **Keycloak** (realm
  `aisafe`, profile `oauth2` in the three services) and each service checks signature, issuer
  (`https://keycloak:8443/realms/aisafe`), audience (`aisafe-services`) and expiration itself.
* Realm roles: `ADMIN`, `FLIGHT_PLANNER`, `MAINTENANCE_ENGINEER`, `AUDITOR` (read only) and `SERVICE`.
* **Services** get their own token with the Client Credentials grant (clients `flight-operations-service`,
  `aircraft-maintenance-service`, `airports-routes-service`, role `SERVICE`).
* **Mutual TLS** on `/internal/**`: the caller presents its certificate, signed by the AISafe CA (`CN=flightops`,
  `CN=aircraft`, `CN=airports`).
* Without the `oauth2` profile (development, tests) the tokens of Assignment 2 are used: HS256 with env `JWT_SECRET`,
  identical in all services; users log in at `POST /api/auth/login` on flight-operations-service (claim `role`).
* `/internal/**` requires role `SERVICE` → a user token gets 403. Public `/api/**` endpoints use the user roles,
  so a service token gets 403 there.
* Every request is written to the `AUDIT` logger (user, roles, method, URI, status, remote address).

## Internal endpoints other services must provide

All return `200` + JSON, `404` if no replica has the resource. A replica that does not hold the resource locally must
ask its peers **before** answering 404 (so callers can treat 404 as final).

### Aircraft & Maintenance

`GET /internal/aircraft/{registration}`

```json
{
  "registrationNumber": "CS-TPA",
  "status": "AVAILABLE",
  "modelName": "A320neo",
  "maxRange": 6300.0,
  "fuelCapacity": 24000.0,
  "activeCapacity": 160,
  "minRunwayLengthMeters": 2100,
  "certificationCategory": "CAT_C"
}
```
`status` ∈ `AVAILABLE | IN_FLIGHT | UNDER_MAINTENANCE | INACTIVE`. `minRunwayLengthMeters` and `certificationCategory` (of the aircraft model) were added in Assignment 3 for step T2 and rule R2; `aircraft.created` carries them too, so `flight-operations-service` keeps them in its copy of the aircraft.

### Airports & Routes

`GET /internal/airports/{iata}`

```json
{ "iataCode": "LIS", "status": "OPERATIONAL", "certifiedModels": ["A320neo", "737 MAX"] }
```
`status` ∈ `OPERATIONAL | CLOSED | UNDER_MAINTENANCE`

`GET /internal/routes/{routeId}`

```json
{
  "routeId": "route-opo-lis",
  "status": "ACTIVE",
  "distanceKm": 277.0,
  "minRangeRequired": 350.0,
  "minCapacityRequired": 100,
  "origin":      { "iataCode": "OPO", "status": "OPERATIONAL", "certifiedModels": ["A320neo"] },
  "destination": { "iataCode": "LIS", "status": "OPERATIONAL", "certifiedModels": ["A320neo"] }
}
```
`status` ∈ `ACTIVE | DEACTIVATED`

### Flight Operations (replica-to-replica only)

| Endpoint | Does (local data only, never forwards) |
|---|---|
| `GET /internal/flights/{flightNumber}` | one flight or 404 |
| `GET /internal/flights?aircraft=REG` | flights of an aircraft |
| `GET /internal/flights/active[?aircraft=REG]` | non-cancelled flights |
| `GET /internal/flights/departures/{iata}?hours=N` | upcoming departures |
| `GET /internal/flights/all` | every local flight, cancelled ones too (the peers' CQRS read models are rebuilt from these) |
| `PATCH /internal/flights/{flightNumber}/cancel` | cancelled flight, 404 if not here, 409 if not cancellable |
| `PATCH /internal/flights/{flightNumber}/complete` | completed flight, 404 if not here, 409 if cancelled, already completed or not departed yet |
| `POST /internal/flights` `{routeId, aircraftRegistration, departureTime, arrivalTime}` | books the flight on THIS instance (the aircraft's owner - sharding by registration); 201 + flight, or the same 4xx a normal booking gets |
| `POST /internal/replicas` `{flight, with revision}` | stores or updates this instance's copy of a flight (replication); kept only if newer (higher revision); 204 |
| `GET /internal/replicas?for=NAME` | the flights here that instance NAME should also hold (its catch-up after a restart, and the periodic repair) |
| `GET /internal/cluster/status` | this instance's status (health, load, flights as owner / backup, peers); gathered by `GET /api/cluster/overview` for the dashboard |

Every flight is kept on the first `flightops.replication.factor` (default 2) instances of its aircraft's
rendezvous-hash ranking; the flight JSON exchanged on these endpoints carries a `revision` number.

## Events (AMQP, Assignment 2)

Between services, changes are announced as events through **one RabbitMQ broker** (`rabbitmq:3-management`, host
`rabbitmq`, port 5672 (AMQP) and 5671 (AMQPS, TLS 1.3, certificate of the AISafe dev CA), user and password
from env `RABBITMQ_HOST`, `RABBITMQ_PORT`, `RABBITMQ_USER`, `RABBITMQ_PASSWORD`). The
external API stays REST.

| What | Name |
|---|---|
| Exchange (topic, durable) for every service's events | `aisafe.events` |
| Dead-letter exchange (topic, durable) | `aisafe.dlx` |
| Queue of one instance (durable, publish/subscribe: **one per instance**, never shared) | `<service>.events.<instance>`, e.g. `flight.events.instance1`, `aircraft.events.instance2` |
| Dead-letter queue of a service, bound to `aisafe.dlx` with **its own name** as key (not `#`) | `<service>.events.dlq`, e.g. `flight.events.dlq` |

Routing keys: `<entity>.<what happened>` — `flight.scheduled`, `flight.cancelled`, `flight.completed`,
`aircraft.created`, `aircraft.status.changed`, `aircraft.maintenance.scheduled`, `aircraft.maintenance.completed`.
Each service publishes only its own entity's keys.

**Every message**: JSON body (`content_type: application/json`, UTF-8), persistent, `message_id` = `eventId`, no
`__TypeId__` header (consumers don't need the publisher's classes). Every body has:

| Field | |
|---|---|
| `eventId` | UUID. The same change always has the same id: a consumer drops one it has already processed |
| `eventType` | e.g. `FlightCompletedEvent` |
| `occurredAt` | ISO-8601 instant (UTC), e.g. `2026-11-20T14:45:00Z` |

**Rules for publishers and consumers**
* Publish through a **transactional outbox** (the event is stored in the same transaction as the change, then
  sent), so no event is lost or sent for a change that was rolled back. Delivery is **at least once**.
* A consumer **acknowledges after processing**, is **idempotent** (`eventId`, or a revision / version), and
  **checks the routing key or `eventType`** before acting (a queue bound to `flight.#` also gets `flight.scheduled`).
* A message that keeps failing goes to the service's dead-letter queue after a few attempts (no endless retries).
* Queues have limits (`x-max-length`, `x-message-ttl`); unknown fields are ignored (new fields don't break anyone).

### Published by Flight Operations

`flight.scheduled` (`FlightScheduledEvent`), `flight.cancelled` (`FlightCancelledEvent`),
`flight.completed` (`FlightCompletedEvent`), each the flight after the change. Assignment 3 adds `flight.pending`
(`FlightPendingEvent`, step T1 of the SFO saga) and `flight.rejected` (`FlightRejectedEvent`, its compensation); a
flight scheduled through the saga is announced with `flight.pending` and then `flight.scheduled` or `flight.rejected`:

```json
{
  "eventId": "8a3c3f7e-5d1b-3b6f-9a52-0c1f7d0e4b21",
  "eventType": "FlightCompletedEvent",
  "occurredAt": "2026-11-20T14:45:00Z",
  "flightNumber": "4f1e9c1a-...",
  "registration": "CS-TPA",
  "aircraftModel": "A320neo",
  "routeId": "route-opo-lis",
  "originAirportIata": "OPO",
  "destinationAirportIata": "LIS",
  "distanceKm": 277.0,
  "fuelBurnRate": 3.8095,
  "scheduledDeparture": "2026-11-20T13:54:00",
  "scheduledArrival": "2026-11-20T14:45:00",
  "estimatedDeparture": "2026-11-20T13:54:00",
  "status": "COMPLETED",
  "revision": 2,
  "durationHours": 0.85
}
```
`durationHours` (scheduled departure to arrival) is **only in `flight.completed`**: a consumer that adds flight hours
never adds them for a booking or a cancellation. `revision` grows with every change of the flight: of two events of
the same flight, the higher revision is the newer. Header `instance`: the flight-ops instance that made the change.

### Published by Aircraft & Maintenance

`aircraft.created`, `aircraft.status.changed`, `aircraft.maintenance.scheduled`, `aircraft.maintenance.completed`:
fields as in `aircraft-maintenance-service/docs/AMQP_CONTRACT.md` (section 2). It consumes `flight.completed`.

**What Flight Operations uses** (its queues are also bound to `aircraft.#`): each instance keeps its own copy of
the aircraft for bookings, instead of calling `GET /internal/aircraft/{registration}` every time.

| Routing key | Fields used | |
|---|---|---|
| `aircraft.created` | `registration`, `modelCode` (the model's name, as `modelName` of the REST API; `modelName` only if `modelCode` is missing), `maxRange`, `fuelCapacity`, `seatingCapacity`, `status`, `occurredAt` | the whole aircraft |
| `aircraft.status.changed` | `registration`, `newStatus`, `occurredAt` | ignored for an aircraft not in the copy yet |
| `aircraft.maintenance.*` | none | each comes with an `aircraft.status.changed` |

Order: an event whose `occurredAt` is older than the copy changes nothing (duplicates, late events). An aircraft not
in the copy is still read once from the REST API, and again when its copy hasn't changed for an hour.

### Published by Airports & Routes

On `aisafe.events` (the same exchange), each with `eventId`, `eventType`, `occurredAt`:

| Routing key | Fields | |
|---|---|---|
| `airport.created` | `iataCode`, `status`, `certifiedModels` | the whole airport |
| `airport.status.changed` | `iataCode`, `newStatus` | `airport.status` is also accepted |
| `airport.certification.added` | `iataCode`, `certifiedModels` (the whole list) or `modelName` (the one added) | |
| `route.created`, `route.updated` | `routeId`, `originIata`, `destinationIata`, `distanceKm`, `minRangeRequired`, `minCapacityRequired`, `status` | the whole route |
| `route.deactivated` | `routeId` | |

**What Flight Operations uses** (its queues are also bound to `airport.#` and `route.#`): all of the above, for
its own copy of the airports and routes, instead of calling `GET /internal/routes/{id}` and
`GET /internal/airports/{iata}` every time. A `route.created` without `minRangeRequired` and `minCapacityRequired`
is ignored (that route is read from the REST API). A change of an airport or route not in the copy yet is ignored
too. Same order rule and REST fallback as for the aircraft.

## SFO Saga (AMQP, Assignment 3)

The orchestrator is in `flight-operations-service` (steps T1 and T4 are local there). Commands and replies go
through the `aisafe.events` exchange as plain JSON. Every command has a new `eventId`, compensations too; a command
sent again because its reply did not come keeps its `eventId`. The replies of T2 and T3 go to one queue shared by
the orchestrator's replicas, `saga.sfo.replies` (dead letters: `saga.sfo.replies.dlq`); a reply whose `eventId` is
not the one of the command the saga waits for (a duplicate, or late) is ignored.

Every command carries `requestedBy`, the user who scheduled the flight (from the token of that request). There is no
token in a message, so a participant that records who caused a change (the event store of Aircraft & Maintenance) uses it.

A participant that gets a command it has already handled must not change anything, but should send its reply
again (the same `result`): the first reply may have been lost, which is why the command came again.

### Step T2 (Airports & Routes)

| Routing key | Direction | Meaning |
|---|---|---|
| `saga.sfo.t2.command` | orchestrator → Airports | `ReserveSlot` |
| `saga.sfo.t2.compensate` | orchestrator → Airports | `ReleaseSlot` (compensation of T2) |
| `saga.sfo.t2.reply` | Airports → orchestrator | result of either command |

Airports consumes both commands from one queue shared by its replicas, `saga.sfo.t2.commands` (dead letters:
`saga.sfo.t2.dlq`), so each command is handled once.

**Command**

```json
{
  "sagaId": "saga-1234",
  "eventId": "evt-5678",
  "step": "T2",
  "action": "ReserveSlot",
  "requestedBy": "planner.user",
  "routeId": "route-opo-lis",
  "flightNumber": "TP100",
  "departure": "2026-12-22T10:00:00Z",
  "arrival": "2026-12-22T11:00:00Z",
  "certificationCategory": "CAT_C",
  "minRunwayLengthMeters": 2100
}
```

- `eventId` must be new for every command (a compensation is a new command with its own `eventId`). A command
  whose `eventId` was already handled changes nothing, and its stored reply is sent again (same `result`).
- `certificationCategory` and `minRunwayLengthMeters` are those of the aircraft model (from the
  `aircraft-maintenance-service` data the orchestrator already holds), so T2 makes no HTTP call during the saga.
- For `ReleaseSlot` only `sagaId`, `eventId` and `action` are needed.
- A message that is not valid JSON, or has no `sagaId`/`eventId`, goes straight to `saga.sfo.t2.dlq`.
- `departure` and `arrival` are ISO-8601 instants in UTC.

**Checks of `ReserveSlot`, in order** (the first one that fails is the `reason`):

1. the route exists and is `ACTIVE`;
2. both airports are `OPERATIONAL` and certified for `certificationCategory`;
3. rule R2 (group 8): the longest runway of each airport is at least `minRunwayLengthMeters`;
4. a departure slot is free at the origin airport in the UTC hour of `departure`.

**Reply**

```json
{
  "sagaId": "saga-1234",
  "eventId": "evt-5678",
  "step": "T2",
  "routeId": "route-opo-lis",
  "result": "RESERVED",
  "reason": "Departure slot reserved at OPO for 2026-12-22T10:00:00Z",
  "occurredAt": "2026-12-22T09:00:01Z"
}
```

`result` is `RESERVED` or `REJECTED` for `ReserveSlot`, and `RELEASED` for `ReleaseSlot` (also when there was
nothing to release). `eventId` is the one of the command being answered.

### Step T3 (Aircraft & Maintenance)

| Routing key | Direction | Meaning |
|---|---|---|
| `saga.sfo.t3.command` | orchestrator → Aircraft | `ReserveAircraft` |
| `saga.sfo.t3.compensate` | orchestrator → Aircraft | `ReleaseAircraft` (compensation of T3) |
| `saga.sfo.t3.reply` | Aircraft → orchestrator | result of either command |

Aircraft consumes both commands from one queue shared by its replicas, `saga.sfo.t3.commands` (dead letters:
`saga.sfo.t3.dlq`). T3 is the pivot of the SFO saga: once it is `RESERVED` the saga only goes forward (T4), so
`ReleaseAircraft` is never sent while a flight is being scheduled. It is sent when a scheduled flight is cancelled
later (see "Cancelling a scheduled flight"). It carries `sagaId`, `eventId`, `step`, `action`,
`requestedBy`, `aircraftRegistration`, `flightNumber` and `reason`.

**Command**

```json
{
  "sagaId": "saga-1234",
  "eventId": "evt-t3-1",
  "step": "T3",
  "action": "ReserveAircraft",
  "requestedBy": "planner.user",
  "aircraftRegistration": "CS-TPA",
  "flightNumber": "TP100",
  "departure": "2026-12-22T10:00:00Z",
  "arrival": "2026-12-22T11:00:00Z"
}
```

Checks: the aircraft is airworthy (`AVAILABLE`, no maintenance due within `[departure, arrival]`) and has a turnaround
of at least 38 minutes (30 + G, G = 8) before and after any other operation of the same aircraft.

**Reply** (this message contract is verified with Pact, variant D0)

```json
{
  "sagaId": "saga-1234",
  "eventId": "evt-t3-1",
  "step": "T3",
  "aircraftRegistration": "CS-TPA",
  "result": "RESERVED",
  "reason": "Aircraft reserved for flight window",
  "occurredAt": "2026-12-22T09:00:02Z"
}
```

`result` is `RESERVED` or `REJECTED` for `ReserveAircraft`, and `RELEASED` for `ReleaseAircraft`.

### Order of the steps

T1 (flight `PENDING`, here) → T2 (slot) → T3 (aircraft) → T4 (flight `SCHEDULED`, here). T2 is rejected → T1 is
compensated (flight `REJECTED`). T3 is rejected → `ReleaseSlot`, then T1 is compensated.

### Cancelling a scheduled flight

The orchestrator consumes `flight.cancelled` (queue `saga.sfo.flight-cancelled`) and gives back what the flight's saga
reserved: `ReleaseAircraft`, and after its reply `ReleaseSlot`, with the `sagaId` that made the reservations and the
messages described above. The participants need nothing new. A flight booked with API v2 has no saga, so nothing is sent.

## Shared bootstrap data

So the sample data lines up across services, use these fixed identifiers:

| Kind | IDs |
|---|---|
| Routes | `route-opo-lis` (OPO→LIS, 277 km, min range 350, min capacity 100), `route-lis-mad` (LIS→MAD, 502 km, 600, 150), `route-mad-opo` (MAD→OPO, 420 km, 500, 120) |
| Airports | `OPO`, `LIS`, `MAD` (operational, certified for at least `A320neo` and `737 MAX`) |
| Airports (A3) | all certified for category `CAT_C` only (A320neo, 737 MAX); `HOR` (Horta, runway 1700 m) and `route-lis-hor` (LIS→HOR) for the R2 rejection scenario |
| Aircraft | `CS-TPA` (A320neo), `CS-TPB` (737 MAX), `CS-TPC` (A320neo), `CS-TPD` (777X), `CS-TPE` (A350) |
| Models | same specs as the PSOFT bootstrap (e.g. A320neo: fuel 24000, range 6300; 737 MAX: fuel 26000, range 6500) |
| Models (A3) | `A320neo` (`CAT_C`, min runway 2100 m), `737 MAX` (`CAT_C`, 2300), `A350` (`CAT_E`, 2800), `777X` (`CAT_E`, 3100) |
