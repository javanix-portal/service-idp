# Contributor instructions

Commands and navigation: [README](README.md). Protocol/configuration: [configuration](docs/configuration.md),
[account deletion](docs/account-deletion.md). Schema is the Flyway DDL; do not duplicate table definitions in docs.
This service uses JDBC; the client-app JPA/Modulith rules do not apply.

## Wiring constraints

- **Internal users, not GitHub ids, are the identity.** `InternalUserService.map` turns an upstream login into a principal named by an internal UUID (attribute `uid`), so token `sub` = `users.id`. `UserDirectory.findOrCreate` creates `users` + `credentials(type, external_id)` rows, race-safe via `on conflict do nothing` and rollback. No auto-linking between credential types; `credentials.type` has a CHECK constraint, so a new provider needs a Flyway migration. The GitHub numeric id is exposed as a separate `github_id` claim by the `OAuth2TokenCustomizer` in `SecurityConfig`. Disabled users (`users.disabled_at`) are denied at login only; existing refresh tokens survive until their `oauth2_authorization` rows are deleted.
- **Clients are config-driven, in Boot's own schema** (`spring.security.oauth2.authorizationserver.client.<key>.*`, no client table). `SecurityConfig.registeredClientRepository` maps those properties to an in-memory repository; it and `authorizationServerSettings` are declared by hand on purpose: Boot's versions are property-conditional, which AOT evaluates at build time (no clients yet), so the AOT image would start without them. The key is the client's internal id: never rename it. Boot has no defaults (PKCE, refresh rotation, scopes, auth method); the chart (`configmap.yaml`) supplies them. Client secrets must be encoded (`{bcrypt}`...): startup fails otherwise (`SecurityConfig.requireEncodedSecret`), unless `idp.allow-noop-secrets=true` (chart value `allowNoopClientSecrets`, set only in `envs/local`; tests set it too).

## AOT and test gotchas


- The `Jdbc*` `@Bean` methods in `SecurityConfig` must return the **concrete types**, not interfaces: Spring Authorization Server's AOT processor matches on bean class, and otherwise the native image loses Jackson hints and JDBC reads fail.
- Jackson's allowlist rejects `java.lang.Long` in principal attributes when persisting an authorization; be careful with ids put into the principal.
- Public clients get no refresh token (Authorization Server default); first-party server-side apps should be confidential clients.
- Tests do not run AOT, so they cannot catch AOT-only wiring problems; verify changes to bean wiring against the real image (`../infrastructure/scripts/local/up.sh`).
- Tests use one Spring context and one database (`PostgresTestBase`). `AuthorizationFlowTest` replaces the GitHub hop with a principal built through `InternalUserService.map` plus the `FACTOR_AUTHORIZATION_CODE` authority; the real GitHub call is not covered automatically.
- JVM tuning: the app-specific heap and caps live in the `Dockerfile` (appended to `JAVA_TOOL_OPTIONS`), the jlink runtime on alpine and the flags are in the `Dockerfile`, Hikari/Tomcat limits in `application.yml`; these were measured as a bundle (see README), so don't change them casually.
- The Actuator exposes only `prometheus`, on the management port 8081 (container-only, set by the chart). Keep `management.server.port` defaulting to `0` in `application.yml`: AOT decides at build time, and an unset or `-1` port compiles the management server out of the image. `SecurityConfig.managementChain` (`@Order(0)`, `/actuator/**`) is needed because the parent filter chains also apply on the management port (otherwise Prometheus gets a 302 to GitHub). The probe stays `GET /.well-known/openid-configuration`.



[Operations](docs/operations.md), [historical measurements](docs/footprint.md) and [TODO](TODO.md) own status and procedures.

Shared Claude roles: [product agents](https://github.com/javanix-portal/infrastructure/blob/main/docs/agents.md).
