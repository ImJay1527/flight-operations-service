# The SFO saga: isolation and idempotency

[Documentation guide](README.md) · [Sequences and states](c4-model.md#the-sfo-saga-succeeds) · [Contract](service-contracts.md#sfo-saga-amqp-assignment-3) · [Resilience](resilience.md)

A saga is a sequence of local transactions. Each one commits at once, so other requests can see and change data in
the middle of a saga, and the broker may deliver any of its messages more than once. This page explains what the system
does about both, and how it is shown on the deployed system. The steps and their order are in the
[C4 scenarios](c4-model.md#the-sfo-saga-succeeds).

## Lack of isolation: the countermeasures

Without them, two sagas could both find the aircraft free, and both would book it.

| Countermeasure | Where | What it prevents |
|---|---|---|
| **Semantic lock** | T1 creates the flight as `PENDING`, and a `PENDING` flight occupies the aircraft like a scheduled one. Two bookings of the same aircraft run one after the other (a row lock per aircraft, on the instance that owns it) | A second saga for an overlapping time does not start: `409` |
| **Re-reading the value, with a version** | T3 rebuilds the aircraft from its event stream, checks the 38 minutes of turnaround, and appends the reservation only if the stream is still at the version it read. Otherwise it reads again | Two sagas that both passed T1 cannot both reserve the aircraft |
| **Version of the saga** | Every change of a saga's row checks its version (optimistic lock) | Two replicas of the orchestrator cannot both move the same saga |
| **Row lock on the airport** | T2 counts the slots of the hour and takes one while it holds the airport's row | Two sagas cannot take the last departure slot |

**Why the first two are both needed.** T1 asks for 30 minutes between flights and T3 for 38 (30 + G), so flights 30 to 38
minutes apart are decided only in T3. T1 is also not enough when the instances cannot reach each other, because then
both holders of an aircraft may accept a flight ([limitations](limitations.md)). T3 has one event store for all
replicas, so it still refuses the second one. T1 remains useful: it refuses most conflicts at once, before any message
is sent.

**What a client sees.** The lock is visible: the flight can be read as `PENDING`, and it becomes `SCHEDULED` or
`REJECTED`. Only a `SCHEDULED` flight can be used.

**Limit of the lock.** A saga that stops halfway would hold the aircraft for ever. Any replica resumes it: a command
without a reply for 30 s is sent again, and a T1 that did not finish in 60 s is compensated.

Flights booked with API v2 take no part in a saga. They respect the lock of T1, but are not reserved in T3.

## Idempotency

Every message has an `eventId`. A command that is sent again keeps its `eventId`; a compensation is a new command.

| Consumer | How it recognises a repeated message | What it does |
|---|---|---|
| T2, Airports & Routes | One reservation per `sagaId` (unique in its table) | Changes nothing, sends the reply again |
| T3, Aircraft & Maintenance | `eventId` in the table of processed events, saved in the same transaction as the reservation | Changes nothing, sends the reply again |
| Orchestrator, replies | The `eventId` is not the one of the command the saga waits for | Ignores it |
| Orchestrator, `flight.cancelled` | The saga is already releasing its reservations, or `CANCELED` | Ignores it |

The participants answer again because the first reply may have been lost: that is why the command came twice.

Repeated messages are harmless but not free. All the replicas read the commands to send from the same table, and at first
each of them sent every command it found there. Under load this multiplied the work of the participants, their replies came
late, and the late ones caused more repetitions: in a load test of 5 minutes there were 2.8 repeated replies per saga. A
replica now locks the commands that it is sending, and the others skip them (`FOR UPDATE SKIP LOCKED`). If it stops before
the broker confirms, the lock goes with it and another replica sends them.

## Shown on the deployed system

`k8s/saga_demo.py` runs in the pipeline, after the deployment, and writes what it saw to `evidence/`. By hand:

```bash
python3 k8s/saga_demo.py concurrent
python3 k8s/saga_demo.py duplicate
```

* **`concurrent`** sends six requests for the same hour at the same moment: one starts a saga, five get `409`. Then it
  starts two sagas 34 minutes apart at the same moment, five times. Both start, one ends `SCHEDULED`, the other
  `REJECTED`, and the event store holds one reservation.
* **`duplicate`** copies every message of a real saga from the exchange and publishes it again as it was, first for a
  flight that is scheduled and then for its cancellation. The saga, the flight, the departure slot and the event stream
  are compared before and after.

Result of 2026-12-24 ([pipeline run](https://github.com/ImJay1527/flight-operations-service/actions/runs/51509830753), k3s, the three real services), with saga and trace ids:

| | Observed |
|---|---|
| [Concurrent, same hour](results/saga-concurrent.md) | In 3 of 3 rounds one saga started and ended `SCHEDULED`, and five requests got `409` |
| [Concurrent, 34 minutes apart](results/saga-concurrent.md) | In 5 of 5 rounds one ended `SCHEDULED` and the other `REJECTED` by T3, with one reservation in the event store |
| [Duplicated messages](results/saga-duplicate.md) | 9 messages published again. The participants repeated the same result, the orchestrator ignored the 8 extra replies, and nothing changed in the three services |

Tests of the same properties: `ConcurrentBookingTest` (20 rounds of two bookings at once), `SfoOrchestratorTest` (two
replicas, a repeated reply, a repeated cancellation) and `SagaIntegrationTest` (every reply is sent twice, with a real
broker).
