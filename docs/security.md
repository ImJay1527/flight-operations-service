# Security

[Documentation guide](README.md) · [Running](running.md) · [Testing](testing.md) · [Operations](operations.md) · [Security](security.md) · [Limitations](limitations.md)

How Flight Operations protects its traffic, its data and its endpoints. The reasons for each choice and the
alternatives: [ADR 0007](decisions/0007-encryption-in-transit-and-at-rest.md).

| Requirement | How |
|---|---|
| Encryption in transit | `tls` profile: HTTPS, **TLS 1.3 only** (a TLS 1.2 client is refused), server and outgoing calls. Outgoing calls to peers and other services trust **only** the AISafe dev CA (`certs/truststore.p12`), and hostname verification stays on. The load balancer also speaks TLS 1.3 on both sides and verifies the instances' certificates. The connection to the message broker too: **AMQPS** (port 5671, TLS 1.3, the broker's certificate checked against the same CA and hostname), and to **Keycloak** (HTTPS, TLS 1.3, port 8443; it has no plain HTTP port) and to the **database of the sagas** (TLS 1.3, certificate and hostname checked; it refuses connections without TLS). The databases of the flights are in the pod of their instance: that traffic never reaches the network. Certificates come from `scripts/generate-dev-certs.sh` (one CA, kept when it is run again; one certificate per service, the load balancer, the broker, Keycloak and the database of the sagas). |
| Encryption at rest | The route assignment of each flight (route, aircraft, model, airports) is stored **AES-256 encrypted** (`common.crypto`: deterministic authenticated encryption, SIV construction, so equality queries still work and tampering is detected). Key from `DATA_ENCRYPTION_KEY` (256 bit, base64), values versioned `enc:v1:` for key rotation; existing rows are encrypted at startup. `select aircraft_registration from scheduled_flight` shows only `enc:v1:...` |
| Authentication | **Keycloak** (realm `aisafe`, profile `oauth2`) issues the tokens. Each instance checks signature, issuer, audience and expiration itself. Without the profile (development, tests) the sample users sign in at `/api/auth/login` and the token is signed with `JWT_SECRET`. [ADR 0019](decisions/0019-keycloak-and-mutual-tls.md) |
| Inter-service authentication | Every service-to-service call carries a token with role `SERVICE`, from Keycloak with the **Client Credentials** grant (reused until a minute before it expires). `/internal/**` accepts only that role and, over TLS, only a caller with this service's certificate (**mutual TLS**). Calls to the other services present the same certificate. |
| Message broker | One user per service (`k8s/rabbitmq-users.json`), without administration rights: it uses only its own queues and publishes only its own routing keys, so the password of one service does not open the queues of the others. The administrator is for people and scripts. Evidence: `BrokerUsersTest`, `SagaIntegrationTest`. |
| Containers | No container of this repository runs as root: the service, its databases, the broker and Keycloak have a user without privileges, cannot get more, and have no Linux capabilities (`securityContext` in `k8s/`). |
| Secrets | None in the repository: `.env` in development (`scripts/generate-dev-secrets.sh`), Kubernetes Secrets in the cluster. |
| Access control | Role-based: user roles come from the token and are checked per endpoint (`@PreAuthorize` on each controller method, `SecurityConfig` for the rest); see the table below. A service token can't call `/api/**`, and a user token can't call `/internal/**`. |
| Audit logging | `AUDIT` logger: user, roles, method, URI, status, duration and client address for every request. |
| CORS (PL2 p.9) | Browsers may call `/api/**` from the origins in `CORS_ALLOWED_ORIGINS` (default `http://localhost:3000,http://localhost:5173`); the custom `X-...` headers are exposed. Not for `/internal/**`. |

## Roles per endpoint

Roles of Keycloak: `ADMIN`, `FLIGHT_PLANNER`, `AUDITOR` (reads everything, changes nothing), `MAINTENANCE_ENGINEER` (works
in Aircraft & Maintenance: no access here) and `SERVICE` (the services). A request without a valid token gets `401`; a
token without the required role gets `403`.

| Endpoint | Method | ADMIN | FLIGHT_PLANNER | AUDITOR | MAINTENANCE_ENGINEER | SERVICE |
|---|---|---|---|---|---|---|
| `/api/v3/flight-operations` | POST | yes | yes | - | - | - |
| `/api/v3/flight-operations`, `/{flightNumber}` | GET | yes | yes | yes | - | - |
| `/api/v3/flight-operations/{flightNumber}/estimated-departure`, `/cancel`, `/complete` | PATCH | yes | yes | - | - | - |
| `/api/v3/sagas/{sagaId}` | GET | yes | yes | yes | - | - |
| `/api/v3/admin/dead-letters/{queue}`, `/reprocess` | GET, POST | yes | - | - | - | - |
| `/api/scheduled-flights` (v2) | POST | yes | yes | - | - | - |
| `/api/scheduled-flights/**` (v2) | GET | yes | yes | yes | - | - |
| `/api/scheduled-flights/{flightNumber}/cancel`, `/complete` (v2) | PATCH | yes | yes | - | - | - |
| `/api/aircraft-utilization/**`, `/api/fuel-efficiency/**` | GET | yes | yes | yes | - | - |
| `/api/cluster/**` (monitoring) | GET | yes | yes | yes | - | - |
| `/internal/**` (instance to instance, with client certificate) | all | - | - | - | - | yes |
| `/actuator/metrics/**`, `/actuator/shutdown` (stub mode only) | | yes | - | - | - | - |
| `/actuator/health/**`, `/actuator/prometheus`, `/swagger-ui.html`, `/v3/api-docs`, `/dashboard` (the page only) | GET | open | open | open | open | open |

Without Keycloak the sample users have the roles of Assignments 1 and 2: `atcc` (ATCC) has the access of a
`FLIGHT_PLANNER`; `operator` (BACKOFFICE_OPERATOR) reads the departures board and `/api/cluster/**`; `technician` and
`supervisor` have no access here; `admin` has all of them. `/api/auth/login` is open and exists only in this mode.

Evidence: `KeycloakSecurityTest`, `MutualTlsTest`, `SecurityIntegrationTest` (no token `401`; wrong role `403` for a backoffice operator and for maintenance
staff; user token on `/internal/**` and service token on `/api/**` `403`), Postman folder **05**.

## Not covered

What a real deployment would add, also listed in [limitations.md](limitations.md):

* **Events are not signed.** A message on the broker is trusted because of the user that may publish it. Those rights
  stop a service from sending the messages of another one, but not every way around them: a user that creates its own
  queues can also make the broker forward messages from them to `aisafe.events`, where the routing key is not checked
  again. Airports & Routes may also write to any queue by its name (`amq.default`), which it needs to send its dead
  letters back. A signature on each message, checked by the three services, would close both.
* **Telemetry is not encrypted in transit.** The traces go to Jaeger, and the logs to Loki, over plain connections inside
  the cluster. So do the queries of the other two services to their own databases.
* **One broker user in Docker Compose**, the development environment: only Kubernetes has one per service.
