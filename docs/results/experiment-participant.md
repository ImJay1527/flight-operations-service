# Experiment 1: a participant stops in the middle of an SFO saga

2026-12-24, times in UTC. Participant: Aircraft & Maintenance (T3), 2 instances.

**Hypothesis.** Stopping one instance is not noticed: the other one handles its commands. With no instance, the sagas wait in `AWAITING_T3` (the command waits in a durable queue) and end by themselves when one is back. In both cases no aircraft is reserved twice and no flight stays `PENDING`.

## Steady state

- `03:24:31` Flight Operations: flightops-0 ready, flightops-1 ready, flightops-2 not ready
- PASS: 5 sagas end SCHEDULED (median 0.40 s)

## Fault A: one instance killed while sagas are running

- `03:24:35` pod `aircraft-maintenance-service-97bb46d5b-l9dcn` killed, with sagas starting every 0.25 s
- `03:24:42` 20 of 20 sagas ended
- PASS: all 20 are accepted and end SCHEDULED (slowest 4.6 s)
- PASS: each flight is reserved exactly once in the event store (reservation events per flight: [1])

## Fault B: no instance for 40 s

- `03:24:53` Flight Operations: flightops-0 ready, flightops-1 ready, flightops-2 ready
- `03:25:35` both instances stopped
- `03:25:41` 5 sagas started: ['AWAITING_T3', 'AWAITING_T3', 'AWAITING_T3', 'AWAITING_T3', 'AWAITING_T3']
- PASS: they are accepted and wait in AWAITING_T3
- PASS: 40 s later they still wait: nothing was lost or given up
- `03:26:15` instances started again
- `03:27:12` 5 of 5 sagas ended
- PASS: they end SCHEDULED by themselves

| Saga | Trace | Flight | State | Time |
|---|---|---|---|---|
| `cc6a4ff7-3f4c-4818-99f6-ba125761dd22` | `411a6924aa4d3c1122ef29a696107ee6` | ef2acd62-2dd6-4bc2-ac9c-f6b9d2c29516 | SCHEDULED | 95.1 s |
| `ec86426e-7689-4b4d-83ed-99e9b67e9792` | `fb82c57de6c62ce0e4773d04127cccad` | bc0f9f45-fe1e-460f-97a9-345102f689f7 | SCHEDULED | 95.1 s |
| `d17251e7-8008-4787-be8a-c81e8af210bc` | `52efb7e9e264907d01523ba2da9b759a` | b39ba688-c45f-473c-9ace-85f360fd61f9 | SCHEDULED | 95.1 s |
| `b9cfb645-0f99-42e3-8313-1228ba073013` | `9c87952630fee275dc517c5437fdf2a4` | cc72acca-da2d-4da0-9278-4ed9ed9d18d8 | SCHEDULED | 95.7 s |
| `5c27ed29-5c46-43ec-a652-bf5609d40370` | `0fa1cb964f8c9f5cebc26da4b11b42aa` | fa570116-ef7d-4c60-bc23-3169b7358e85 | SCHEDULED | 95.8 s |

- PASS: each flight is reserved exactly once in the event store (reservation events per flight: [1])
