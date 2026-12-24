# Concurrent sagas for the same aircraft

2026-12-24, times in UTC. Aircraft CS-TPA, route-opo-lis, flights of one hour.

## The same window: the semantic lock decides (T1)

Six requests for the same hour, sent at the same moment. The first flight to be `PENDING` holds the aircraft.

- `04:36:21` round 1: answers [202, 409, 409, 409, 409, 409], sagas ['SCHEDULED']
- PASS: one saga starts, the others are refused with 409
- PASS: the one that started ends SCHEDULED
- `04:36:22` round 2: answers [202, 409, 409, 409, 409, 409], sagas ['SCHEDULED']
- PASS: one saga starts, the others are refused with 409
- PASS: the one that started ends SCHEDULED
- `04:36:24` round 3: answers [202, 409, 409, 409, 409, 409], sagas ['SCHEDULED']
- PASS: one saga starts, the others are refused with 409
- PASS: the one that started ends SCHEDULED

## 34 minutes apart: the aircraft's own data decides (T3)

T1 asks for 30 minutes between two flights and accepts both. T3 asks for 38 (30 + G) and reads the event stream of the aircraft again before it adds the reservation, at the version it read.

| Round | Flight | Saga | Trace | State | Reason |
|---|---|---|---|---|---|
| 1 | 17d8ce0f-9a2d-408e-bb9c-2ca13e92c08f | `b6209cb4-41f4-42ce-b66c-e356bd0f6348` | `2e51749866824473c120a347024b5910` | SCHEDULED |  |
| 1 | 74821be4-f844-4c68-8b68-c874aaebe935 | `b4420c1d-bd52-4a6f-95fd-74d09e3119f4` | `27fc2c127a9267d683b03db88569eb86` | REJECTED | T3 rejected (Turnaround violation (< 38 min) with reservation b6209cb4-41f4-42ce-b66c-e356bd0f6348 [2035-02-17T09:00:00Z .. 2035-02-17T10:00:00Z]) |
| 2 | 27b87bd0-f032-4aba-9940-c40cdbf4d65b | `01725562-96ac-48da-9d17-fe3f9f282667` | `6da4b826c0886d1839b7727f689dd819` | SCHEDULED |  |
| 2 | 8e16d97f-c60d-4ae5-ba44-5bb4c667919d | `b2f7f789-dec3-41a2-a456-d1abd4ee8088` | `cb86bc4e37a749281df4e81de30d5b69` | REJECTED | T3 rejected (Turnaround violation (< 38 min) with reservation 01725562-96ac-48da-9d17-fe3f9f282667 [2031-03-05T10:34:00Z .. 2031-03-05T11:34:00Z]) |
| 3 | ad13bd9f-8a1c-45b4-ae79-d0acb571ddf1 | `f25e629c-6456-4340-8ce0-258b85fb0984` | `cacb749bff5b052e959b32dfe661dd71` | SCHEDULED |  |
| 3 | ee58d6cb-3be8-4e6b-9198-0461e1d89122 | `ac722bd7-7627-41e5-84f4-d4c445c191e6` | `9e90cf364dd030463926a37d814fd647` | REJECTED | T3 rejected (Turnaround violation (< 38 min) with reservation f25e629c-6456-4340-8ce0-258b85fb0984 [2032-10-23T09:00:00Z .. 2032-10-23T10:00:00Z]) |
| 4 | 2a22ecd0-0a80-412b-9b36-928966c12b71 | `5ed13bef-10d5-4589-9f1b-7b72e929bd97` | `eb7ca450539325b89a437c396142a991` | SCHEDULED |  |
| 4 | 16bff022-c42f-4c3c-b537-16387664663b | `15461e56-7030-40fc-b213-74c7799c3b61` | `19f41ca8ecd79926af9eddbe8520634d` | REJECTED | T3 rejected (Turnaround violation (< 38 min) with reservation 5ed13bef-10d5-4589-9f1b-7b72e929bd97 [2031-06-21T09:00:00Z .. 2031-06-21T10:00:00Z]) |
| 5 | 82ea0474-3bc1-4415-a5c9-8323b92aaa3d | `24b5dc07-6002-498c-b961-7b16dfe2071d` | `92c518280b0193ba7eb75843d8e78584` | SCHEDULED |  |
| 5 | 711d77c0-dc4a-4d78-95f2-01773bf12d33 | `86a48f28-a0ae-4774-a2f5-9437070a2dcc` | `fb45e2b5503088e538e167486d15c252` | REJECTED | T3 rejected (Turnaround violation (< 38 min) with reservation 24b5dc07-6002-498c-b961-7b16dfe2071d [2034-06-24T09:00:00Z .. 2034-06-24T10:00:00Z]) |

- PASS: both sagas of every round start ([[202, 202], [202, 202], [202, 202], [202, 202], [202, 202]])
- PASS: in every round one is SCHEDULED and the other REJECTED
- PASS: the event store holds one reservation per round ([1, 1, 1, 1, 1])
- PASS: each flight has the state of its saga
