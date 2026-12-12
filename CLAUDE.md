# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Repository

`service-idp`: the portal's OIDC identity provider (Spring Authorization Server, **GitHub as the only upstream login**, PostgreSQL via JDBC, no JPA). Java 25, Spring Boot 4.2.0, Spring Security 7.2.0, Flyway, Jackson 3. Moved out of the `infrastructure` repository (`authServer/`, history kept) on 2026-12-05. Maven commands run from the repository root.
- Layout: `src/` the app, `deploy/Dockerfile` (build context = repository root), `deploy/chart` the Helm chart (built on the library chart `portal-lib`, pulled from `oci://ghcr.io/javanix-portal/charts`), `deploy/local/values-local.yaml` the k3d values (**including the list of OIDC clients, one per portal app**), `.github/workflows/` (ci: chart check, image, chart publish; security).
- Names stay `auth-server` for the image, chart, Helm release and Kubernetes Service (other apps reach `auth-server.idp.svc.cluster.local`); the namespace is `idp`, the database and role `idp`.
- Versioning: the git tag `vX.Y.Z` is the only version (pom `${revision}`, Chart.yaml stamped by CI). Release with the Release button (Actions > `release`, guide `../internal-ci/docs/release.md`): notes under `## [Unreleased]` of CHANGELOG.md, merge the pull request it opens; never push a tag by hand.
- App chart convention: non-secret settings go into a ConfigMap rendered as Spring config; secrets are mounted as files named after the Spring property and imported with `configtree:`, never as env vars. Secret values must not appear in values files. The Secrets the chart references (`auth-server-db`, `auth-server-github`, `auth-server-clients`) are created locally by `../infrastructure/scripts/local/up.sh`, in production they are Sealed Secrets.
- Platform side (cluster, Postgres, observability, runbooks) lives in the infrastructure repository; the namespace `idp` carries the label `portal.dev/db-access=true` (set by `scripts/install.sh`) so the Postgres NetworkPolicy lets it in. The chart also ships an ingress NetworkPolicy from `portal-lib` (only kube-system/Traefik reaches port 9000).
- Verified after the move: `helm lint` and `helm template` only; `up.sh` with the new layout was not re-run.

`README.md` has the full detail (configuration table, footprint measurements, native-image findings, operations). `TODO.md` lists what is still open. Check both before larger changes.

## Commands

```bash
./mvnw test                                  # needs Docker: Testcontainers starts postgres:17-alpine
./mvnw test -Dtest=AuthorizationFlowTest     # one class
./mvnw test -Dtest=UserDirectoryTest#methodName   # one method
./mvnw -Pjvm-aot package                     # build with Spring AOT processing (run with -Dspring.aot.enabled=true)
./mvnw -Pnative spring-boot:build-image      # GraalVM native image via buildpacks (7-9 min; not re-verified after later changes)
../infrastructure/scripts/local/up.sh                # k3d cluster, platform, Secrets, then this server (builds the image); http://localhost:9000
../infrastructure/scripts/local/redeploy.sh idp      # rebuild the image from this working tree and roll it out
```

`infrastructure/scripts/local/up.sh` reads GitHub OAuth credentials from a git-ignored `infrastructure/scripts/local/.env` (`GITHUB_CLIENT_ID`, `GITHUB_CLIENT_SECRET`). Never commit it. Without real credentials the app starts but the GitHub hop cannot complete. Smoke test: `curl -u m2m:m2m-secret -d grant_type=client_credentials -d scope=api http://localhost:9000/oauth2/token`.

## Architecture

- **Two security filter chains** (`SecurityConfig`): `@Order(1)` the authorization-server endpoints (OIDC on, unauthenticated browsers redirected to `/oauth2/authorization/github`); `@Order(2)` the login chain (`oauth2Login` with `InternalUserService` as user service).
- **Internal users, not GitHub ids, are the identity.** `InternalUserService.map` turns an upstream login into a principal named by an internal UUID (attribute `uid`), so token `sub` = `users.id`. `UserDirectory.findOrCreate` creates `users` + `credentials(type, external_id)` rows, race-safe via `on conflict do nothing` and rollback. No auto-linking between credential types; `credentials.type` has a CHECK constraint, so a new provider needs a Flyway migration. The GitHub numeric id is exposed as a separate `github_id` claim by the `OAuth2TokenCustomizer` in `SecurityConfig`. Disabled users (`users.disabled_at`) are denied at login only; existing refresh tokens survive until their `oauth2_authorization` rows are deleted.
- **Clients are config-driven, in Boot's own schema** (`spring.security.oauth2.authorizationserver.client.<key>.*`, no client table). `SecurityConfig.registeredClientRepository` maps those properties to an in-memory repository; it and `authorizationServerSettings` are declared by hand on purpose: Boot's versions are property-conditional, which AOT evaluates at build time (no clients yet), so the AOT image would start without them. The key is the client's internal id: never rename it. Boot has no defaults (PKCE, refresh rotation, scopes, auth method); the chart (`configmap.yaml`) supplies them. Client secrets must be encoded (`{bcrypt}`...): startup fails otherwise (`SecurityConfig.requireEncodedSecret`), unless `idp.allow-noop-secrets=true` (chart value `allowNoopClientSecrets`, set only in `envs/local`; tests set it too).
- **`RpLogoutFilter`** serves `/connect/logout` (added to the first chain before the library's `LogoutFilter` position, where the library registers its own logout filter, so that one is never reached): verifies the hint's signature itself, ignores expiry, redirects only to a registered URI, ends the IdP session, shows a neutral 200 page otherwise. It also does the single logout: deletes the user's authorizations for every client and has `BackchannelLogout` POST a `logout_token` to every client with `idp.backchannel-logout-uris.<key>` (carried into the `RegisteredClient` as the client setting `settings.client.backchannel-logout-uri`; the chart renders it from `clients.<key>.backchannelLogoutUri`, not into Boot's client schema). The user is the IdP session's principal name, else the hint's subject when the hint names a registered client.
- **Account deletion** (`AccountEraseFilter`, `AccountDeletion`; design `docs/account-deletion.md`): erases user, credentials, authorizations and consents in one transaction and queues `account_deletion_notice` rows; `BackchannelLogout.deliverAccountDeleted` sends the logout token with the extra event `urn:javanix-portal:event:account-deleted`, retried by a 5-minute job, dropped after 30 days. `POST /account/erase` (`AccountEraseFilter`, its own `@Order(-1)` chain: stateless, CSRF off, permitAll; nothing else is loosened) is the app backends' server-to-server erase: client_secret_basic against the registered clients (401 + `WWW-Authenticate: Basic`), form `id_token_hint` verified by `IdTokenHint` (shared with `RpLogoutFilter`) with its single `aud` equal to the authenticated client (400), then `AccountDeletion.delete`; answers 200 JSON `{"redirect":<idp.account-deleted-url or null>}`, idempotent. No deletion by GET, no token in a URL. There is no browser deletion page (the fallback was removed 2026-12-12); `/account/delete` is an unknown authenticated path of the login chain. `StaleSessionGuard` (first chain and login chain, after `SecurityContextHolderFilter`) invalidates a session whose `users` row is gone, so the login starts again.
- **`AuthorizationCleanup`** is a scheduled job (hourly, one-day retention, constants) deleting stale `oauth2_authorization` rows (Spring never does); relies on the `created_at` column of that table.
- Schema is Flyway (`src/main/resources/db/migration`: `V1__init.sql`, `V2__account_deletion_notice.sql`), applied at startup: Spring's authorization/consent tables adapted for Postgres plus `users`/`credentials`.
- The signing key is generated by Boot at every start (there is no `jwkSource` bean), so tokens do not survive restarts. This is a known TODO.

## Gotchas

- The `Jdbc*` `@Bean` methods in `SecurityConfig` must return the **concrete types**, not interfaces: Spring Authorization Server's AOT processor matches on bean class, and otherwise the native image loses Jackson hints and JDBC reads fail.
- Jackson's allowlist rejects `java.lang.Long` in principal attributes when persisting an authorization; be careful with ids put into the principal.
- Public clients get no refresh token (Authorization Server default); first-party server-side apps should be confidential clients.
- Tests do not run AOT, so they cannot catch AOT-only wiring problems; verify changes to bean wiring against the real image (`../infrastructure/scripts/local/up.sh`).
- Tests use one Spring context and one database (`PostgresTestBase`). `AuthorizationFlowTest` replaces the GitHub hop with a principal built through `InternalUserService.map` plus the `FACTOR_AUTHORIZATION_CODE` authority; the real GitHub call is not covered automatically.
- JVM tuning: the app-specific heap and caps live in the `Dockerfile` (appended to `JAVA_TOOL_OPTIONS`), the jlink runtime on alpine and the flags are in the `Dockerfile`, Hikari/Tomcat limits in `application.yml`; these were measured as a bundle (see README), so don't change them casually.
- The Actuator exposes only `prometheus`, on the management port 8081 (container-only, set by the chart). Keep `management.server.port` defaulting to `0` in `application.yml`: AOT decides at build time, and an unset or `-1` port compiles the management server out of the image. `SecurityConfig.managementChain` (`@Order(0)`, `/actuator/**`) is needed because the parent filter chains also apply on the management port (otherwise Prometheus gets a 302 to GitHub). The probe stays `GET /.well-known/openid-configuration`.
