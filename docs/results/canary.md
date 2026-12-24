# Canary, 2026-12-24 (times in UTC)

`k8s/canary-demo.sh`: a good version, then a faulty one.

```
== A good version (now: flightops:dev)
03:30:01  flightops-1 gets flightops:good-032955; the other 1 pod(s) keep flightops:dev
partitioned roll out complete: 1 new pods have been updated...
03:30:49  warming up flightops-1 (100 requests of each query, not measured)
03:30:59  requests of the clients: 90% old version, 10% new version
03:30:59  measuring flightops-1 for 60 s
            requests, version, status:     524 dev 200
            requests, version, status:      58 good-032955 200
            62 requests, 0.0% errors (limit 5%), p95 up to 14 ms (limit 500 ms): OK
03:31:59  requests of the clients: 50% old version, 50% new version
03:31:59  measuring flightops-1 for 60 s
            requests, version, status:     290 dev 200
            requests, version, status:     290 good-032955 200
            294 requests, 0.0% errors (limit 5%), p95 up to 8 ms (limit 500 ms): OK
partitioned roll out complete: 2 new pods have been updated...
03:33:48  requests of the clients: 100% old version, 0% new version
03:33:49  promoted: every pod runs flightops:good-032955

== A faulty version: the probes pass, half of the answers are 500
03:33:56  flightops-1 gets flightops:faulty-032955; the other 1 pod(s) keep flightops:good-032955
partitioned roll out complete: 1 new pods have been updated...
03:34:44  warming up flightops-1 (100 requests of each query, not measured)
03:34:53  requests of the clients: 90% old version, 10% new version
03:34:53  measuring flightops-1 for 60 s
            requests, version, status:      27 faulty-032955 200
            requests, version, status:      31 faulty-032955 500
            requests, version, status:     522 good-032955 200
            62 requests, 50.0% errors (limit 5%), p95 up to 13 ms (limit 500 ms): NOT OK
03:35:53  FAILED with 10% of the requests
03:35:53  requests of the clients: 100% old version, 0% new version
partitioned roll out complete: 2 new pods have been updated...
03:36:42  rolled back: every pod runs flightops:good-032955
Detected and rolled back to flightops:good-032955.
```
