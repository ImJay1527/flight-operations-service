# 0017. API v3 with scheduled and estimated departure, and the end of v2

- Status: Accepted
- Date: 2026-12-23
- Requirement: Assignment 3, WP5 (API evolution and deprecation), variant A0

## Context

The group's breaking change is A0: `departureTime` is replaced by `scheduledDeparture` and `estimatedDeparture`, both
in ISO-8601 with UTC offset. Version 2 must stay available, and its responses must carry `Deprecation` and `Sunset`.

The API of Assignment 2 has no version in its path (`/api/scheduled-flights`). **Assumption:** that is version 2.

## Decision

- **Version 3** is `/api/v3/flight-operations`: schedule (through the SFO saga), read, cancel, complete, and
  `PATCH .../{flightNumber}/estimated-departure`.
- **`estimatedDeparture` is real data,** not a copy of the scheduled time: it starts equal to it and changes with a
  delay. It is stored with the flight, replicated by revision, projected to the read model and sent in the events.
- An estimate is information only. It never changes the schedule or the time window that holds the aircraft, and it
  cannot be before the scheduled departure.
- Times are stored in UTC and returned with the offset `Z`. A request may use any offset.
- **Version 2** answers as before, on the same data. Every answer, errors included, has:

| Header | Value | Standard |
|---|---|---|
| `Deprecation` | `@1798502400` (2026-12-29) | RFC 9745 |
| `Sunset` | `Wed, 30 Jun 2027 00:00:00 GMT` | RFC 8594 |
| `Link` | `</api/v3/flight-operations>; rel="successor-version"` | RFC 8288 |

## Deprecation plan

| When | What |
|---|---|
| 2026-12-29 | v3 available; v2 deprecated: headers on every answer, marked as deprecated in the OpenAPI document |
| until 2027-06-30 | both work; v2 gets corrections only; its remaining use is watched in `http_server_requests` by `uri` |
| from 2027-06-30 | v2 may be removed: `410 Gone` with the `Link` to v3 |

The reports (`/api/fuel-efficiency`, `/api/aircraft-utilization`) did not change and are not deprecated.

## Alternatives considered

- **Version in a header or media type.** Keeps the URLs, but is harder to see, test and route; the statement uses the path.
- **Add the new fields to v2 as well.** Not a breaking change, but the old field without an offset would stay for ever.
- **Always return `estimatedDeparture` equal to `scheduledDeparture`.** Meets the format and gives clients nothing.

## Consequences

- Two representations of the same flight are maintained until the sunset date.
- A booking made with v2 does not run the saga: it checks this service's own flights, but reserves neither a slot (T2)
  nor the aircraft in Aircraft & Maintenance (T3). Clients that need those guarantees must use v3.
- Cancelling is the same in both versions; the reservations of a flight scheduled with v3 are released ([0018](0018-cancelling-releases-the-reservations.md)).

## Evidence

`DeprecatedApiFilterTest`, `FlightOperationViewTest`, `EstimatedDepartureTest`, `ReplicaStoreTest`.
