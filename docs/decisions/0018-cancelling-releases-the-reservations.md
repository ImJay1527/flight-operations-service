# 0018. Cancelling a flight releases its slot and its aircraft

- Status: Accepted
- Date: 2026-12-23
- Requirement: Assignment 3, WP1 (consistency across the services of the SFO saga)

## Context

The SFO saga reserves a departure slot (T2, Airports & Routes) and the aircraft (T3, Aircraft & Maintenance). When a
scheduled flight was cancelled, only `flight.cancelled` was published and neither service consumes it: the slot and the
aircraft stayed reserved for a flight that no longer existed.

## Decision

- The orchestrator consumes `flight.cancelled` from its own durable queue, shared by the replicas, and sends
  `ReleaseAircraft` and then `ReleaseSlot`, the reverse of the order in which they were reserved.
- The commands, the replies and the idempotency rules are those the contract already had, so the other services do not
  change.
- The saga's row records it: `SCHEDULED → RELEASING_T3 → RELEASING_T2 → CANCELED`.
- The flight is cancelled first and at once. The releases follow in the background.

This is not a compensation of the saga, which ended successfully. T3 stays its pivot.

## Alternatives considered

- **Each service consumes `flight.cancelled`.** Less code here, but two other services would have to map a flight to a
  saga, and nobody would know whether both had released.
- **Call the orchestrator from the cancel endpoint.** A replica that stops between the cancellation and the call would
  leave the reservations for ever. The event is written in the same transaction as the cancellation (outbox, [0012](0012-event-outbox-and-publisher-confirms.md)).
- **A cancellation saga that releases first and cancels last.** The flight would look scheduled while its slot was
  already given away.

## Consequences

- For a short time after a cancellation the aircraft is still reserved in Aircraft & Maintenance, and a new flight in
  the same window may be refused in T3. Trying again works.
- While the saga store is down the event waits in the queue; it is not sent to the dead-letter queue.
- A flight booked with API v2 has no saga and no reservations, so nothing is released.

## Evidence

`SfoOrchestratorTest`, `FlightCancelledListenerTest`, `SagaIntegrationTest` (a real broker).
