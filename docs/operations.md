# IdP operations


- **Disable a user:** `update users set disabled_at = now() where id = '<uuid>';` blocks new logins only. Existing refresh tokens keep working until revoked: also `delete from oauth2_authorization where principal_name = '<uuid>';` (by design of the stock services, not automated yet, see TODO).
- **Probes:** `GET /.well-known/openid-configuration` is unauthenticated and returns 200; the Actuator exposes only `prometheus`, on the management port 8081 (container-only; `MANAGEMENT_SERVER_PORT` is set by the chart; the default is 0, a random port, because AOT decides at build time and needs a port different from the app's). Added 2026-12-02 so the platform can scrape the IdP; the footprint with it was not re-measured.
- **Migrations** run at startup (Flyway).

## Delivery

The image/chart/release/service name is auth-server; namespace/database/role is idp.
Client registrations and local values are in deploy/local/values-local.yaml. Production readiness is tracked in [TODO](../TODO.md).
Release metadata is .github/release.json; use the [shared release process](https://github.com/javanix-portal/internal-ci/blob/main/docs/release.md).
The chart publishes with the same version as the image. Shared chart/configuration rules belong to the
[platform contract](https://github.com/javanix-portal/infrastructure/blob/main/docs/contracts/application-platform-v1.md); IdP-specific probes are described above.

## Checks

Discovery: GET /.well-known/openid-configuration. A local token smoke request is:

```bash
curl -u m2m:m2m-secret -d grant_type=client_credentials -d scope=api http://localhost:9000/oauth2/token
```

The m2m credentials are local example values only. Real GitHub sign-in must be checked in a browser;
a token/discovery check does not exercise that upstream hop. Tests use an upstream principal fixture.

## Logout limits

Ending the IdP session does not end the upstream GitHub browser session; GitHub may sign the user in silently again.
Normal back-channel logout delivery is best-effort, so a client unavailable during notification can retain its app session.
Account-deletion notices use the separate retry mechanism documented in [account deletion](account-deletion.md).
Stable signing keys remain a prerequisite in TODO; a restart with regenerated keys affects old hints and tokens.
