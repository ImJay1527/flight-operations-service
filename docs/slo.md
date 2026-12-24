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

The same load runs first as a warm-up, until the auto-scaler has added its instances and all are ready. Its latency is in
the report too, without a limit.

Result of 2026-12-24 ([pipeline run](https://github.com/ImJay1527/flight-operations-service/actions/runs/51539310321), 30 queries/s and 2 sagas/s for 60 s, [details](results/slo.md)): every SLO met.

| Service | Availability | Latency, p95 | Sagas within 5 s | p95 in the warm-up |
|---|---|---|---|---|
| Flight Operations | 100% | 222 ms | 100% | 492 ms |
| Aircraft & Maintenance | 100% | 31 ms | | 196 ms |
| Airports & Routes | 100% | 33 ms | | 265 ms |

### What the load test found

Three earlier runs of the same day did not meet the SLOs, always on slower runners. Availability stayed at 100%, but the p95
of Flight Operations was 2.5 s, 0.57 s and 1.75 s. There were two causes:

| Cause | How it was seen | Correction |
|---|---|---|
| Every replica sent the saga commands that it found in the shared table, so the participants handled the same command several times, and answered each time | With a load of 5 minutes: 2.8 repeated replies per saga, 73 sagas without a reply for 30 s, none of the measured ones finished within 5 s | A command is sent by one replica only ([saga.md](saga.md#idempotency)). Then: 0.24 repeated replies per saga, no saga waited 30 s |
| The load makes the auto-scaler add two instances, one after the other. Here they share one machine, and a starting instance takes the CPU of those that answer | The latency in the request logs is highest while they start; on slow runners that lasted for the whole minute measured | The warm-up. The rate and the limits did not change |

The second one is not solved for the clients, only kept apart: with one node, scaling out costs latency before it helps.
Nodes of their own for the new instances would avoid it.

A later run missed only the SLO of the sagas (1.6% within 5 s; p95 0.19 s), for another reason. T2 took 0.2 s and T3 20 to
46 s: MongoDB, the read database of Aircraft & Maintenance, had restarted four times, and that service writes to it after each
reservation, before it answers, so the commands piled up in the queue. The probable cause is its memory limit of 384 MiB,
shared with the probes that run in the same container. `k8s/deploy.sh` now gives it 768 MiB, and the pipeline keeps the
restarts and their reason. A read database that is down should not delay a command: that change belongs to that service.

Another run missed the three SLOs of Flight Operations (availability 98.13%, p95 1.5 s, no saga within 5 s). Half a minute
before the measured minute, Kubernetes had restarted RabbitMQ: its liveness probe ran `rabbitmq-diagnostics`, which starts an
Erlang VM each time, and with the CPU busy it did not answer within 15 s. The probes now only open the AMQPS port.

One minute under load does not prove 30 days of 99.5%. It shows that the system meets the levels at this rate if it has
the CPU it needs; the whole system on one small machine has little to spare.
