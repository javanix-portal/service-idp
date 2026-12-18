# Open identity-provider work

Reviewed against source, tests, chart and workflows. This review did not exercise GitHub login, a cluster or production.
Commands and current configuration are in [README](README.md) and [configuration](docs/configuration.md).

## Implementation gaps

- [ ] **Stable signing key.** `SecurityConfig` still relies on Boot's per-start key generation. Load a key from a mounted Secret
  with a stable `kid`; define local provisioning and an overlap/rotation procedure before relying on restart continuity.
- [ ] **Run tests in CI.** `.github/workflows/ci.yml` has no Maven test job; `deploy/Dockerfile` packages with `-DskipTests`.
  Add the existing Docker-dependent suite to CI. Base images already have digests; pin the remaining version-tagged Actions separately.
- [ ] **Disable-user revocation.** `disabled_at` blocks new login, but there is no administrative disable flow that deletes
  existing authorizations and notifies clients. Implement revocation together with the disable operation and test refresh/session behaviour.
- [ ] **Rate limiting and client-secret rotation.** Define and verify limits for `/oauth2/token` and `/account/erase`,
  plus the client-secret rotation procedure. Platform ingress controls belong in infrastructure; document any IdP-specific enforcement here.
- [ ] **Test the GitHub user-info HTTP hop.** `InternalUserService` mapping is covered separately from the upstream request;
  add a stubbed HTTP test for successful and failing provider responses.

## Environment verification

- [ ] Verify production issuer, HTTPS/forwarded headers, secure cookies, GitHub callback and client redirect/back-channel URLs
  using the existing chart's ConfigMap/Secret mounts. Provisioning and backups belong to [infrastructure](https://github.com/javanix-portal/infrastructure/blob/main/TODO.md).
- [ ] Exercise sign-in, RP logout, portal-wide deletion and app-down callback delivery with real applications.
  App erasure handlers, `/account/delete` and the three frontend flows already exist; validate delivery/failure behaviour rather than reimplementing them.
  Use [account deletion](docs/account-deletion.md) and [operations](docs/operations.md).
- [ ] Measure concurrent login/token traffic and memory on the target node; idle/curl-loop measurements in [footprint](docs/footprint.md)
  do not establish throughput, latency or the production memory limit.

## Deferred product decisions

- Admin tooling and an audit trail for user/client changes; login/user-creation audit events.
- A second upstream provider, explicit account linking and per-app access control require a product decision and design first.
- Custom login/consent branding and ru/uk signed-out text: agree the required pages and language selection before implementation.
- Third-party clients: review consent and access policy when one is actually introduced. First-party consent is intentionally off.

The supported deployment is one replica with an in-memory IdP login session. Shared/sticky sessions become work only if that constraint changes.
Applications retain their existing server-side sessions under the shared auth contract. JVM/AOT is the current image path;
native-image experiments and alternative-server comparisons are historical context, not deployment prerequisites.
