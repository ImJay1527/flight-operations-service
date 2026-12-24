# 0021. Canary deployment with the StatefulSet partition and Traefik weights

- Status: Accepted
- Date: 2026-12-24
- Requirement: Assignment 3, WP5, variant D0 (canary deployment of Flight Operations, with a demonstrated rollback)

## Context

A new version must first serve a small part of the requests, and be withdrawn if it misbehaves. Flight Operations is a
StatefulSet: each pod owns some of the aircraft and has its own databases
([0008](0008-kubernetes-statefulset-and-discovery.md)). A second set of pods next to the first would be a second
cluster, without the data.

## Decision

- **The canary is one of the existing pods.** The StatefulSet's `partition` gives the new version to the last pod only.
  It keeps its name, disks and aircraft.
- **Traefik divides the clients' requests** between two Services, `flightops-stable` and `flightops-canary`, which
  select the pods by revision: 10% to the new version, then 50%.
- **The decision is automatic** (`k8s/canary.sh`): after each step the error rate and the p95 of the canary's own
  metrics are compared with limits (5% and 500 ms by default). Too few requests to decide also counts as a failure.
- **The new pod is warmed up first**, with requests made inside it: the first ones of a new JVM are slow, and in the first
  pipeline run a good version was rejected with a p95 just above the limit. The limits stay the same.
- **Rollback starts with the weights**: the clients leave the new version at once, and only then is the pod restored.
- The auto-scaler is held at the current number of pods meanwhile, since a new pod would get the new version.

## Alternatives considered

- **Rolling update alone.** It only looks at the probes: a version that is ready but answers `500` would reach every pod.
- **Blue-green.** Needs the double of the pods and a copy of every database.
- **Argo Rollouts or Flagger.** They do this analysis, but manage Deployments (Argo Rollouts does not support
  StatefulSets) and are one more component to run.

## Consequences

- The weights apply to the **clients' requests**. The other pods still ask the canary for the flights it owns, so a
  fault in `/internal` reaches more than 10% of the clients. Every flight also has a copy on another pod
  ([0002](0002-two-copies-of-every-flight.md)).
- The two versions run together: the messages, `/internal` and the database schema must stay compatible with the
  previous version. The contract tests cover the messages of the other services.
- With 2 pods, one is the canary and the other serves the rest.

## Evidence

`k8s/canary-demo.sh`, in the pipeline (job *Whole system on k3s*): a good version is promoted, and one that answers
`500` to half of the requests is rolled back. [Result of 2026-12-24](../results/canary.md): the faulty version was
rejected with 10% of the requests and 50% of errors, and the clients left it 60 s after they first reached it.
