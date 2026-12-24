# Duplicated messages

2026-12-24, times in UTC. The broker delivers at least once. Here every message of a saga is copied from the exchange and published again as it was, with the same `eventId`.

## A flight is scheduled

- PASS: the saga ends SCHEDULED (`26422810-e0e2-4097-bd61-7452985a3614`)
- PASS: the messages seen are those of the contract (saga.sfo.t2.command, saga.sfo.t2.reply, saga.sfo.t3.command, saga.sfo.t3.reply)
- `04:36:40` `saga.sfo.t2.command` published again, eventId `a48b25a0-2254-489e-8aa5-3fb66ec6359f`
- `04:36:40` `saga.sfo.t2.reply` published again, eventId `a48b25a0-2254-489e-8aa5-3fb66ec6359f`
- `04:36:40` `saga.sfo.t3.command` published again, eventId `f413c62e-ec9a-48b9-abd8-80d34b7cfdf1`
- `04:36:40` `saga.sfo.t3.reply` published again, eventId `f413c62e-ec9a-48b9-abd8-80d34b7cfdf1`
- PASS: each repeated command is answered again, with the same result (RESERVED/RESERVED/RESERVED, RESERVED/RESERVED/RESERVED)
- PASS: the orchestrator ignores every repeated reply (4 ignored)
- PASS: saga: unchanged
- PASS: flight: unchanged
- PASS: departure slots: unchanged
- PASS: events of the aircraft: unchanged

State before and after: saga SCHEDULED with 5 steps, flight SCHEDULED, slot ['RESERVED'], 1 event(s) of this saga in the event store.

## The same flight is cancelled

- PASS: the messages seen are those of the contract (flight.cancelled, saga.sfo.t3.compensate, saga.sfo.t3.reply, saga.sfo.t2.compensate, saga.sfo.t2.reply)
- `04:36:49` `flight.cancelled` published again, eventId `ea7ce6c9-5ae7-3221-8cd7-794556fd6fd1`
- `04:36:49` `saga.sfo.t3.compensate` published again, eventId `520c1be2-e9d0-422c-9ccb-071e1217edae`
- `04:36:49` `saga.sfo.t3.reply` published again, eventId `520c1be2-e9d0-422c-9ccb-071e1217edae`
- `04:36:49` `saga.sfo.t2.compensate` published again, eventId `5cb91863-3760-43a9-9478-62c26240a214`
- `04:36:49` `saga.sfo.t2.reply` published again, eventId `5cb91863-3760-43a9-9478-62c26240a214`
- PASS: each repeated command is answered again, with the same result (RELEASED/RELEASED/RELEASED, RELEASED/RELEASED/RELEASED)
- PASS: the orchestrator ignores every repeated reply (4 ignored)
- PASS: saga: unchanged
- PASS: flight: unchanged
- PASS: departure slots: unchanged
- PASS: events of the aircraft: unchanged

State before and after: saga CANCELED with 8 steps, flight CANCELED, slot ['RELEASED'], 2 event(s) of this saga in the event store.
