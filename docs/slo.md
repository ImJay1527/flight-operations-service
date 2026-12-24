# Service levels: SLIs, SLOs and SLA

[Documentation guide](README.md) · [Running](running.md) · [Testing](testing.md) · [Operations](operations.md) · [Security](security.md) · [Limitations](limitations.md)

An SLI is what is measured, an SLO the value we want for it, and the SLA what we would promise a client, with some
margin. All of them are about the **external API** (`/api/**`): probes and calls between instances do not count.

| Service | SLI | SLO | SLA |
|---|---|---|---|
| Flight Operations | availability: answers that are not `5xx` | 99.5% | 99% |
| Flight Operations | latency, p95 | 500 ms | 1 s |
| Flight Operations | SFO sagas that finish (scheduled or compensated) within 5 s | 95% | 90% |
| Aircraft & Maintenance | availability | 99.5% | 99% |
| Aircraft & Maintenance | latency, p95 | 500 ms | 1 s |
| Airports & Routes | availability | 99.5% | 99% |
| Airports & Routes | latency, p95 | 500 ms | 1 s |

The window is 30 days. 99.5% leaves an error budget of 3 h 36 min a month. If more than half of it is spent, the next
version waits until the cause is fixed.

* A `503` counts as an error, also when it is the intended answer (a new saga refused because Airports & Routes is
  down): the client did not get what it asked for.
* 500 ms is the limit of the shared alert `HighP95Latency`, so the alert means that the SLO is in danger.
* The time of a saga is measured from the request to its last step, compensations included.

## Queries (Prometheus)

```promql
# availability, per service
1 - sum by (application) (increase(http_server_requests_seconds_count{uri=~"/api/.*",status=~"5.."}[30d]))
  / sum by (application) (increase(http_server_requests_seconds_count{uri=~"/api/.*"}[30d]))

# p95, per service
histogram_quantile(0.95, sum by (application, le) (rate(http_server_requests_seconds_bucket{uri=~"/api/.*"}[5m])))

# sagas finished within 5 s
sum(increase(sfo_saga_duration_seconds_bucket{le="5.0"}[30d])) / sum(increase(sfo_saga_duration_seconds_count[30d]))
```

## Verification under load

`python3 k8s/slo.py` runs a load test through the entry of the cluster (k6, `loadtest/system.js`: queries to the three
services and SFO sagas at a constant rate), measures each SLI with Prometheus over that time, and fails if an SLO is
not met. It is a step of the pipeline (job *Whole system on k3s*); the result is in the artifact `evidence`.

Result of 2026-12-24 ([pipeline run](https://github.com/ImJay1527/flight-operations-service/actions/runs/51498989604), 30 queries/s and 2 sagas/s for 60 s, [details](results/slo.md)): every SLO met.

| Service | Availability | Latency, p95 | Sagas within 5 s |
|---|---|---|---|
| Flight Operations | 100% | 132 ms | 100% |
| Aircraft & Maintenance | 100% | 47 ms | |
| Airports & Routes | 100% | 50 ms | |

**Two of the later runs did not meet them** (05:40 and 06:50 UTC): availability stayed at 100%, but the p95 of Flight
Operations was 2.5 s and 0.57 s, and in the first one only 17% of the sagas ended within 5 s. The request logs show why. The
load makes the auto-scaler add two instances, one after the other, and here all of them share one machine: a starting
instance takes the CPU of those that answer. The runners of GitHub differ in speed, and on the slowest ones the two starts
lasted for the whole minute that was measured:

| Start of an instance, before the load | p95 under load | |
|---|---|---|
| 26 s | 0.12 s | met |
| 28 s | 0.22 s | met |
| 30 s | 0.30 s | met |
| 38 s | 0.57 s | not met |
| 48 s | 2.46 s | not met |

The same load now runs first as a warm-up, until the number of instances is final, and then the 60 s are measured. The
rate and the limits are the same. The latency during the warm-up is in the report of each run, because clients do notice it:
with one node, scaling out costs latency before it helps. Nodes of their own for the new instances would avoid it.

One minute under load does not prove 30 days of 99.5%. It shows that the system meets the levels at this rate if it has
the CPU it needs; the whole system on one small machine has little to spare.
