# 0019. Keycloak tokens for users and services, and mutual TLS between instances

- Status: Accepted (replaces the service tokens of [0007](0007-encryption-in-transit-and-at-rest.md) where Keycloak runs)
- Date: 2026-12-24
- Requirement: Assignment 3, WP4 (OAuth2, service-to-service authentication, mTLS, secrets)

## Context

Until Assignment 2 the three services shared one secret: whoever had it could create a token for any user or service,
and this service both kept the passwords and signed the tokens. An internal call was trusted because of its token alone.

## Decision

- **Keycloak issues every token** (realm `aisafe`, shared by the three services). This service is a resource server:
  it checks the signature (RS256), issuer, audience (`aisafe-services`) and expiration locally. Keycloak's public keys
  are kept once fetched, so requests are accepted while Keycloak is down.
- **Calls to other services and instances use the Client Credentials grant** (client `flight-operations-service`, role
  `SERVICE`). A token is reused until a minute before it expires; if Keycloak is down then, it is used until it expires.
- **Mutual TLS on `/internal/**`**: the caller must also present a certificate signed by the AISafe CA and issued to
  this service (`CN=flightops`), the only one that uses these endpoints. The other paths ask for no certificate.
- **Keycloak is reached over HTTPS only** (TLS 1.3, a certificate of the AISafe CA), by the services and by the load
  balancer: a service sends its client secret there, and gets back the keys that every token is checked with.
- **No secret is in the repository.** The application has no default for any of them and does not start without them.
- It is the profile `oauth2`. Without it (development on one computer, tests) the shared-secret tokens still work, and
  the sample users exist. With it, `/api/auth/login`, its users and those tokens do not exist.

### User token or service token

| Call | Token sent | Why |
|---|---|---|
| Client → this service | user | the role of the user decides what is allowed |
| This service → its other instances | service | the first instance has already checked the user; `/internal/**` must refuse users |
| This service → Aircraft & Maintenance, Airports & Routes (REST) | service | reads data that does not depend on the user |
| Saga commands (AMQP) | none: the broker's user and TLS | a saga can outlive the user's token; who asked for it is kept in the saga (`startedBy`) and its history |

## Alternatives considered

- **Propagate the user's token.** The other service would know the user and could decide by role, but every service would
  have to accept users on its internal endpoints, and a call made later (saga, replication) would have an expired token
  or no user at all.
- **Ask Keycloak about each token (introspection).** A revoked token would stop at once; every request would depend on
  Keycloak. Tokens live 15 minutes instead.
- **Certificates only, without a service token.** The certificate says which service calls but carries no roles, and it
  is lost behind a proxy that ends TLS.
- **Require a certificate on every path.** Users and Prometheus have none.

## Consequences

- A role removed in Keycloak still works until the token expires (at most 15 minutes).
- Keycloak's keys are fetched again only for an unknown key: to stop trusting a leaked signing key, the instances must
  be restarted.
- If Keycloak is down for longer than a token lasts, internal calls fail as if the other instance were down.
- The address of Keycloak is part of every token (issuer), so the three services must change it together. `k8s/deploy.sh`
  gives all of them the same one.

## Evidence

`KeycloakSecurityTest` (wrong signature, issuer, audience and expired tokens, the shared-secret tokens, each role),
`MutualTlsTest` (no certificate, another service's certificate, the right one), `ServiceTokensTest`.
