# service-idp (auth-server)

OIDC identity provider for the sibling apps: Spring Authorization Server with **GitHub as the only upstream login**, internal users with their own stable `sub`, PostgreSQL via JDBC. Runs on a plain JVM (AOT processing and tuned flags) in a jlink-minimized image of about 100 MB.

**Status: working and tested, not yet deployed.** What is still open is in [TODO.md](TODO.md).

## Stack

Java 25, Spring Boot 4.2.0, Spring Security 7.2.0 (the Authorization Server is part of Security 7: `spring-security-oauth2-authorization-server:7.2.0`), Spring MVC, Spring JDBC (no JPA), Flyway, PostgreSQL 17, Jackson 3. Package `com.javanix.idp`, artifact `com.javanix:auth-server`.

## Run
The local environment lives in the sibling repository [`infrastructure`](https://github.com/davydov-vyacheslav/javanix-infrastructure) (checked out next to this one as `../infrastructure`): a k3d cluster with the shared Postgres (CloudNativePG), the Secrets this server needs, and the other apps. `infrastructure/scripts/local/up.sh` builds this repository's image (`deploy/Dockerfile`, context = the repository root), deploys the chart in [`deploy/chart/`](deploy/chart) with [`deploy/local/values-local.yaml`](deploy/local/values-local.yaml) and waits for it. Needs `docker`, `k3d`, `kubectl`, `helm`.

```bash
# ../infrastructure/scripts/local/.env (git-ignored):
#   GITHUB_CLIENT_ID=...        GitHub OAuth App, callback http://localhost:9000/login/oauth2/code/github
#   GITHUB_CLIENT_SECRET=...
../infrastructure/scripts/local/up.sh                 # idempotent: cluster, platform, Secrets, then this server
../infrastructure/scripts/local/redeploy.sh idp       # after editing this repository: rebuild the image and roll it out (fresh tag per build)
../infrastructure/scripts/local/down.sh               # deletes the cluster and its data
```

Without real GitHub credentials the app still starts; only the GitHub login hop cannot complete. `deploy/local/values-local.yaml` configures the local clients: the apps of the portal (`rwx`, `skills`, `pinmap`), and two more,: `demo-app` (public, PKCE, redirect `http://localhost:8081/login/oauth2/code/idp`) and `m2m` (client credentials, secret `m2m-secret`).

```bash
curl -u m2m:m2m-secret -d grant_type=client_credentials -d scope=api http://localhost:9000/oauth2/token
```

The server runs in namespace `idp` and talks to the shared Postgres in namespace `persistence` (`postgres-rw.persistence.svc.cluster.local`), in its own database `idp` owned by its own role. Chart conventions: everything that is not secret (datasource URL, issuer, flags, the clients list) is rendered into a ConfigMap, mounted as `/config/application.yaml`. Secrets (database login, GitHub OAuth App, client secrets) come from existing Secrets (`database.existingSecret`, `github.existingSecret`, `clientSecrets.existingSecret`) and are **mounted as files, not environment variables**: each file is named after the Spring property it sets and is imported with `spring.config.import=configtree:/secrets/`. A client with `secretKey` has its secret mounted as the file `spring.security.oauth2.authorizationserver.client.<key>.registration.client-secret`, so nothing secret sits in values or in the ConfigMap. The only environment variable is `SPRING_CONFIG_ADDITIONAL_LOCATION=file:/config/`. Changing a Secret needs a pod restart.

## Configuration

Plain Spring properties; in the Kubernetes chart everything that is not secret is rendered into a ConfigMap and secrets are mounted as files (see "Run").

| Setting | Meaning |
|---|---|
| `spring.datasource.url` (`DB_URL`), `.username`, `.password` | PostgreSQL (the defaults read `DB_URL`, `DB_USER`, `DB_PASSWORD`) |
| `spring.security.oauth2.client.registration.github.client-id`, `.client-secret` | the GitHub OAuth App, the only upstream (defaults read `GITHUB_CLIENT_ID`, `GITHUB_CLIENT_SECRET`) |
| `spring.security.oauth2.authorizationserver.issuer` | fixed issuer URL. Empty: derived from each request's `Host`. Set it behind an ingress |
| `server.request.header.forwarded.strategy` (`FORWARD_HEADERS_STRATEGY`) | `framework` behind an ingress (default `none`) |
| `server.servlet.session.cookie.secure` (`SESSION_COOKIE_SECURE`) | `true` when the issuer is served over HTTPS (cookie is always `SameSite=Lax`) |
| `spring.security.oauth2.authorizationserver.client.<key>.*` | the OAuth clients, see below |
| `idp.account-deleted-url` | optional http(s) URL the browser is redirected to (302) in the JSON answer of `POST /account/erase` (chart: `accountDeletedUrl`; local: `http://portal.localhost:9000/#account-deleted`); the only redirect target, never taken from the request; empty = `{"redirect":null}` |
| `idp.backchannel-logout-uris.<key>` | optional per client key: the http(s) URL the IdP POSTs the back-channel logout token to on sign-out (chart: `clients.<key>.backchannelLogoutUri`); a client without an entry is not notified |

Clients use **Spring Boot's own property schema**; there is no client table and no synchronization step. `SecurityConfig` turns the properties into an in-memory `RegisteredClientRepository`. The key `<key>` is the client's internal id, which authorizations and consents in the database point at: **never rename a key** (the `client-id` that apps use may differ from it). Removing a client from the configuration removes it at the next start; its stored authorizations then fail to resolve and should be deleted from `oauth2_authorization` by hand.

```yaml
spring.security.oauth2.authorizationserver:
  client:
    rwx:                                          # internal id
      registration:
        client-id: rwx
        client-secret: "{bcrypt}$2a$10$..."       # encoded with an id prefix; leave out for a public client
        client-authentication-methods: client_secret_basic   # none for a public client
        authorization-grant-types: authorization_code,refresh_token   # or client_credentials
        redirect-uris: https://rwx.example.com/login/oauth2/code/idp
        post-logout-redirect-uris: https://rwx.example.com/
        scopes: openid,profile
      require-proof-key: true                     # Boot's default is false: set it
      require-authorization-consent: false
      token:
        reuse-refresh-tokens: false               # Boot's default is true: false gives rotation
        access-token-time-to-live: 5m             # optional
        refresh-token-time-to-live: 8h            # optional
```

Unlike the old custom setup, Boot has no defaults for scopes, grant types, authentication method, PKCE or rotation and does not validate secrets itself. The Helm chart fills in the defaults (authorization code + refresh, `openid`/`profile`, PKCE, rotation, `client_secret_basic` when a secret is given, `none` otherwise), so a chart client only lists what differs. Using the properties directly you must set them. This server adds one check: a client secret without an encoder prefix such as `{bcrypt}` makes startup fail, unless `idp.allow-noop-secrets=true` (chart: `allowNoopClientSecrets`, only set for local development).

Behaviour that follows from this, all covered by tests:

- PKCE is required for `authorization_code` when `require-proof-key` is true (and always for public clients).
- Refresh tokens rotate when `reuse-refresh-tokens` is false: a used refresh token stops working. **Public clients get no refresh token** (the Authorization Server's default); first-party server-side apps should be confidential clients.
- Expired-authorization cleanup runs hourly and keeps rows for one day after their newest timestamp (constants in `AuthorizationCleanup`).

## What is implemented

- Two security filter chains: authorization-server endpoints (OIDC enabled, RP-initiated logout) and a login chain (`oauth2Login`, GitHub). A browser without a session is redirected to GitHub.
- JDBC `RegisteredClientRepository`, `OAuth2AuthorizationService`, `OAuth2AuthorizationConsentService`. `V1__init.sql` holds all tables (one migration: nothing was deployed before it was squashed): Spring's schema adapted for Postgres (`blob` -> `text`, `timestamp` -> `timestamptz`) plus the users tables.
- Internal users (`UserDirectory`, `InternalUserService`): the first login through an upstream provider creates a row in `users` (id and timestamps only, plus `disabled_at`) and one in `credentials` (`type`, `external_id`, unique per pair; `type` is CHECK-limited to `github`, extend it with a migration when a provider is added). The principal handed to the Authorization Server is named by the internal id, so the issued token `sub` is the internal UUID. A disabled user cannot log in (`access_denied`). No auto-linking between credential types.
- `github_id` claim: the immutable numeric GitHub id is added to access and ID tokens (`OAuth2TokenCustomizer`), the key an app uses to link an `oidc` login to an existing `github` credential.
- Config-driven clients through Boot's `spring.security.oauth2.authorizationserver.client.*` properties, held in memory (`SecurityConfig.registeredClientRepository`).
- RP-initiated logout (`RpLogoutFilter`, `/connect/logout`, GET and POST), in place of the library's endpoint (which finds the hint through `oauth2_authorization` rows and answers 400 once cleanup has deleted them). The `id_token_hint` is trusted only if its signature verifies against this server's keys, the issuer is this server and `aud` is exactly one registered client (an access token, recognised by its `scope` claim, is refused); expiry is ignored. The client comes from `aud`; the redirect goes only to a `post-logout-redirect-uris` entry of that client (exact match, `state` echoed). Every request to the endpoint invalidates the IdP's own session and clears `JSESSIONID`; a valid hint also deletes that user's authorizations for that client. Everything else (invalid hint, no hint, unregistered or missing URI) gets a 200 page "You are signed out" with no redirect. Like any RP-initiated logout it can be triggered cross-site (it only signs out). The IdP session ends, but the upstream GitHub session does not. Hints signed by an earlier key (the key is regenerated at each start) count as invalid.
- Back-channel logout (OIDC Back-Channel Logout 1.0, OP side, `BackchannelLogout`): on a logout with a known user (the IdP session's principal, else the hint's subject for a registered client) the server deletes that user's authorizations for all clients and POSTs `logout_token=<jwt>` (`application/x-www-form-urlencoded`) to every client with `idp.backchannel-logout-uris.<key>`. Asynchronous and best effort (3 s timeouts, one retry, a warning on failure, nothing is replayed). The token is signed RS256 with the server's key (verify against `/oauth2/jwks`), header `typ: logout+jwt`, claims `iss`, `aud` (client id), `iat`, `exp` (+2 min), `jti`, `sub` (the same internal id as in the ID token) and `events` with `http://schemas.openid.net/event/backchannel-logout`, no `nonce`. All configured clients are told, because the server does not know which apps hold a session; a receiver without a session for `sub` should answer 2xx anyway. The receiver's endpoint must be reachable from the IdP pod (in-cluster address, NetworkPolicy of the app).
- Account deletion (`AccountEraseFilter`, `AccountDeletion`, design in [docs/account-deletion.md](docs/account-deletion.md)): the only way is the server-to-server `POST /account/erase` (below), which erases the user's authorizations, consents, credentials and user row in one transaction and queues a notice per client with a back-channel URI (`account_deletion_notice`). The notice is the back-channel logout token with the extra event `urn:javanix-portal:event:account-deleted` (so a receiver that only knows logout still ends sessions and answers 2xx), retried every 5 minutes until 2xx, dropped after 30 days. The receiving app must erase that `sub`'s data and answer 2xx for an unknown `sub`. The counter `idp.accounts.deleted` is the only audit record; the ids are never reused and a new GitHub login makes a new user. An app backend erases a user after its own confirmation dialog with `POST <issuer>/account/erase` (`AccountEraseFilter`, own filter chain: no login session, no CSRF token): HTTP Basic with the app's `client_id`/`client_secret` (`client_secret_basic`, checked against the registered clients), form body `id_token_hint=<ID token>` (the logout rules, `IdTokenHint`, and its single `aud` must be that client). Answer 200 `application/json` `{"redirect":"<idp.account-deleted-url>"}` (`null` when unset), `Cache-Control: no-store`; repeated calls give the same answer and queue nothing; 401 with `WWW-Authenticate: Basic` for bad client authentication, 400 for a bad hint or another client's `aud`, nothing deleted in both cases. The app sends its user's browser to the `redirect`. The erase does not end the user's browser session at the IdP; `StaleSessionGuard` (login chain and authorization endpoints) drops a session whose `users` row is gone, so the login starts again and no token is issued for the erased `sub`. There is no browser page for deletion: `/account/delete` is not a route and behaves like any unknown authenticated path.
- Cleanup of expired authorizations (`AuthorizationCleanup`; `oauth2_authorization.created_at` is our addition to Spring's table): the Authorization Server never deletes them. A row goes when its newest timestamp (creation or any token expiry) is older than the retention; abandoned logins that never got a token are included.

## Tests

`./mvnw test` (Docker required: Testcontainers starts `postgres:17-alpine`). 30 tests, one Spring context and one database for all of them:

- `AuthorizationFlowTest`: the real endpoints through MockMvc (including `/userinfo` with the issued access token). The GitHub hop is replaced by a principal built through the same `InternalUserService.map` the login chain uses, plus the `FACTOR_AUTHORIZATION_CODE` authority that the real login provider adds. Covers authorization code + PKCE, `sub` and `github_id`, stable `sub` across logins, refresh rotation and reuse, public clients, PKCE enforcement, wrong verifier, consent asked once and remembered, client credentials, bad secret, redirect to GitHub, discovery and JWKS with the configured issuer, RP-initiated logout (registered redirect accepted, unregistered one not followed; expired but signed hint with no authorization row; session ended; that user's rows deleted and others kept; forged signature, foreign key, wrong issuer, unknown client, access token, unsigned, garbage, empty and missing hints never redirect; new authorization needs login again), disabled users, upstream without a stable id.
- `UserDirectoryTest`: create once, same id afterwards, concurrent first logins create exactly one user, disabled flag, credential type CHECK.
- `MaintenanceTest`: cleanup keeps what it should; the configured clients are registered as intended (public vs confidential, rotation, PKCE, consent).

Not covered by the automated tests: the call to GitHub itself (verified by hand with real logins, see below).

## Operations

- **Disable a user:** `update users set disabled_at = now() where id = '<uuid>';` blocks new logins only. Existing refresh tokens keep working until revoked: also `delete from oauth2_authorization where principal_name = '<uuid>';` (by design of the stock services, not automated yet, see TODO).
- **Probes:** `GET /.well-known/openid-configuration` is unauthenticated and returns 200; the Actuator exposes only `prometheus`, on the management port 8081 (container-only; `MANAGEMENT_SERVER_PORT` is set by the chart; the default is 0, a random port, because AOT decides at build time and needs a port different from the app's). Added 2026-12-02 so the platform can scrape the IdP; the footprint with it was not re-measured.
- **Migrations** run at startup (Flyway).
- **Versioning and release:** the version is the git tag `vX.Y.Z` of this repository, nothing else: `pom.xml` keeps the placeholder `${revision}` (the build passes `-Drevision`), and `deploy/chart/Chart.yaml` is stamped at package time. Release with the Release button (Actions > `release` > Run workflow: it opens a pull request that turns `## [Unreleased]` of CHANGELOG.md into the entry of the next version; merging it makes the annotated tag; guide: `internal-ci/docs/release.md`). `.github/workflows/ci.yml` then builds `ghcr.io/<owner>/auth-server:X.Y.Z` (and `X.Y`) and pushes the chart `oci://ghcr.io/<owner>/charts/auth-server:X.Y.Z` of the same version. Main and pull requests build and test the image but push nothing. Production sets `image.tag: X.Y.Z`. Details: the release guide in the `internal-ci` repository (`docs/release.md`). To take a newer `portal-lib`, bump the dependency in `deploy/chart/Chart.yaml` and run `helm dependency update deploy/chart`.

## Footprint and tuning

Everything from here on is the measurement log behind the choice of JVM + AOT + tuned flags + jlink. It was done on the earlier spike code; the later changes (config-driven clients, cleanup job, scheduling) were not re-measured.

### The tuning

Build: `./mvnw -Pjvm-aot package` runs Spring AOT processing (`process-aot`); run with `-Dspring.aot.enabled=true`. Runtime flags (set in the `Dockerfile` via `JAVA_TOOL_OPTIONS`):

| Flag | Why |
|---|---|
| `-Dspring.aot.enabled=true` | use build-time generated bean definitions instead of runtime config parsing |
| `-XX:+UseSerialGC` | no parallel GC threads/structures; smallest footprint for small heaps |
| `-Xmx96m` | cap the heap (the default would be a quarter of the container limit) |
| `-Xss512k` | thread stack 512k instead of 1M |
| `-XX:MaxMetaspaceSize=96m` | cap class metadata |
| `-XX:ReservedCodeCacheSize=32m` | cap the JIT code cache (default reserves far more) |
| `-XX:TieredStopAtLevel=1` | C1 compiler only: less compile memory and CPU, lower peak speed (irrelevant at IdP load) |
| `-XX:MaxDirectMemorySize=16m` | cap NIO direct buffers |

App-level: Hikari pool 3 (`minimum-idle: 1`), Tomcat `threads.max: 20`. Image: a `jlink`-minimized Java runtime (21 modules chosen with `jdeps` plus a few extras) on `alpine:3`; see "Further trimming (second round)" for why. The previous variant (stock `eclipse-temurin:25-jre-alpine`, 262 MB, about 7 MB less RSS) is the same Dockerfile with a plain `FROM eclipse-temurin:25-jre-alpine` runtime stage.

Caveat: the tuned bundle was measured as a whole and also changed the base image (alpine/musl) and the container limit. How much each flag contributes individually was **not** measured. `-Xmx96m` was validated only with 350 light requests; revisit with real traffic.

## Measurements

Linux arm64 containers on Docker Desktop (4 CPU), Postgres 17, one run each, RSS read from `/proc/1/status`. Load = 350 requests (token + discovery + JWKS) from a curl loop, so it shows memory behaviour, not throughput.

| Variant | Startup | RSS idle | RSS after load | Image |
|---|---|---|---|---|
| JVM, default flags | 4.0 s | 243 MB | 267 MB | 415 MB |
| JVM + AOT | 3.3 s | 240 MB | 259 MB | 415 MB |
| JVM + AOT + tuning, stock alpine JRE | 3.7 s | 145 MB | 154 MB | 262 MB |
| **JVM + AOT + tuning + jlink runtime (this repo)** | 2.3 s | **155 MB** | **162 MB** | **103 MB** |
| Native, no heap limit | 0.36 s | 202 MB | 213 MB | 148 MB |
| Native, `-Xmx64m` | 0.35 s | 167 MB | 157 MB | 148 MB |

Where the tuned JVM's memory is (Native Memory Tracking, committed, JDK image so absolute RSS differs): heap about 40 MB (the `-Xmx96m` cap is not binding), metaspace about 38 MB, class space about 7 MB, symbols about 10 MB, shared class archive about 14 MB, code cache about 9 MB, thread stacks about 3.5 MB. Roughly 80 MB is class metadata and code: the cost of the classes loaded, not of the heap.

## Further trimming (measured)

Idle RSS, same tuned image, 256 MB limit, single run:

| Change | RSS idle | Result |
|---|---|---|
| baseline | 147.7 MB | |
| `-XX:+UseCompactObjectHeaders` | 147.7 MB | no effect (startup 2.2 s -> 1.8 s) |
| virtual threads (`spring.threads.virtual.enabled`) | 146.3 MB | about -1 MB |
| `-Xss256k -XX:-UsePerfData` | 147.1 MB | about -0.5 MB |
| `spring.main.lazy-initialization=true` | 141.0 MB | about -6 MB, startup 1.6 s; moves cost to first requests |
| all except lazy-init | 145.3 MB | about -2 MB |

Conclusion: more JVM flags do not help. The remaining footprint is loaded classes.

## Further trimming (second round, measured)

Same tuned image as baseline (idle RSS 148.2 MB, after 100 token requests 154.3 MB, image 262 MB), same harness, single run each, all variants passed the functional checks (token endpoint, GitHub redirect, self-test).

| Change | Idle RSS | After load | Image | Verdict |
|---|---|---|---|---|
| 1. Flyway removed from the runtime (migrations applied outside) | 147.3 MB | 153.0 MB | 261 MB | about -1 MB, not worth it |
| 2. Trimmed libs (no `tomcat-embed-websocket`/`-el`, `log4j-*`, `snakeyaml`; config as `.properties`) | 146.2 MB | 152.2 MB | 261 MB | about -2 MB, not worth it |
| 1 + 2 together | 146.2 MB | 152.1 MB | 260 MB | about -2 MB |
| 3. Java 25 AOT cache (training run, `-XX:AOTCache`, `-XX:AOTMode=on`) | 146.7 MB (anon 115, file 32) | 150.6 MB | **335 MB** (+73) | RSS unchanged (anonymous -10 MB, file-backed +9 MB), startup unchanged (2.0 s), image much bigger: not worth it here |
| 4. `jlink` runtime (21 modules, `alpine:3` base) | 155.3 MB | 162.5 MB | **103 MB** | image -60%, RSS +8 MB |
| 4b. `jlink` + `--generate-cds-archive` | 154.1 MB | 160.3 MB | 133 MB | RSS still +6 MB; CDS archive costs 30 MB of image |

Conclusions:

- Unused libraries are never loaded, so removing them does not free memory, and they are too small to matter for the image (the app jar is about 30 MB, the JRE base is the rest). Worth doing only to reduce the attack surface and the update burden.
- The AOT cache did not reduce memory or startup in this setup and adds the cache file to the image.
- `jlink` is the only change that matters for size (262 -> 103 MB) and costs a few MB of RSS. If image size matters (pulls on k3s nodes, registry storage), it is the one to take; if only RAM matters, skip it.
- Module list used (from `jdeps` on the extracted Spring Boot layout, `java -Djarmode=tools -jar app.jar extract`): `java.base, java.compiler, java.desktop, java.instrument, java.management, java.net.http, java.prefs, java.scripting, java.security.jgss, java.sql.rowset, jdk.jfr, jdk.unsupported` plus `jdk.crypto.ec, java.naming, java.sql, java.xml, java.logging, jdk.zipfs`.

Pitfalls met while measuring (not application bugs):

- The AOT training run must be started with `--entrypoint java` when the image's `ENTRYPOINT` is `java -jar`; otherwise the JVM flags are silently passed to the application as program arguments, and nothing is recorded.
- `-Dspring.context.exit=onRefresh` did not stop the application in this setup (Boot 4.2.0 / Spring Framework 7.1); the training run kept serving until killed. A runnable alternative: make the app exit itself after exercising its endpoints (`System.exit(0)` from an `ApplicationRunner`), since the cache is only written on a normal JVM exit.
- The temporary self-test runner and the client seeding were two `ApplicationRunner`s with no defined order, so on an empty database the self-test could run first and fail. Both are gone from the code now (clients come from configuration, the checks became tests).

## Native image (GraalVM) findings

`./mvnw -Pnative spring-boot:build-image` builds a Linux native image through buildpacks inside Docker (7-9 min, about 7.7 GB peak). It works, with one trap:

- **The `@Bean` methods must return the concrete types** `JdbcRegisteredClientRepository` and `JdbcOAuth2AuthorizationService`, not the interfaces. Spring Authorization Server's AOT processor (`OAuth2AuthorizationServerBeanRegistrationAotProcessor`) matches on `registeredBean.getBeanClass()`; with interface return types it never contributes the Jackson reflection hints, and every read from JDBC fails at runtime with `Could not resolve type id 'java.util.Collections$UnmodifiableMap' ... PolymorphicTypeValidator denied resolution`. (Root cause found by reading the Security 7.2.0 sources; the fix was verified in a native build with a temporary self-test runner. The native build was **not** repeated after the later changes, see TODO.)
- Native total RSS is not lower than the tuned JVM: 157 MB, of which 87 MB anonymous and 80 MB file-backed pages of the roughly 110 MB executable. The tuned JVM: 125 MB anonymous, 23 MB file-backed. File-backed pages are reclaimable, so native has about 30% less non-reclaimable memory.
- Native gives: startup 0.35 s, image 148 MB. It costs: long builds and a stricter closed world. For an always-on IdP restarted rarely, the tuned JVM was judged the pragmatic choice.

## Gotchas found

- **Boot's property-conditional auto-configuration and AOT.** `OAuth2AuthorizationServerAutoConfiguration` registers the in-memory client repository only when clients are configured, and Spring evaluates that condition at **AOT processing time**, when no client is configured yet. The AOT image then starts with `RegisteredClientRepository ... could not be found`, while the tests (no AOT) pass. `SecurityConfig` therefore declares the repository and `AuthorizationServerSettings` itself, from the public `OAuth2AuthorizationServerProperties`. Only a run of the real image shows this class of problem.

- **`sub` was the raw GitHub id** with the stock `oauth2Login` setup (verified: `sub: "9931946"` equal to `github_id: 9931946`), with no IdP-internal user id, and a second upstream (Google) would have mixed two id spaces in `sub`. Resolved by the internal users table above (`sub` is now the internal UUID; `github_id` stays a separate claim). Verified on 2026-12-01 with real GitHub logins: `sub` is a UUID equal to `users.id`, `github_id` is unchanged, a second login gave the same `sub`, and `users`/`credentials` stayed at one row each.

- Spring Initializr offered Boot `4.2.0.RELEASE`, which does not exist on Maven Central; the parent version in `pom.xml` is `4.2.0`.
- Jackson allowlist: `java.lang.Long` in the principal's attributes is rejected on JVM too (persisting an authorization fails). GitHub's user `id` arrives as `Integer` today; if it ever exceeds `int` range, storing the login principal would break. Keep in mind when choosing the linking claim.
- `JdbcTemplate`-based services store tokens/attributes as `text` in Postgres, as the schema comment instructs.

## Verified and not verified

Verified:

- The 22 automated tests above.
- A real login through GitHub on 2026-12-01, twice: authorization code + PKCE exchange for `demo-app`; `sub` is a UUID equal to `users.id`, `github_id` is unchanged (integer), the second login gave the same `sub`, and `users`/`credentials` stayed at one row each. The authorize URL was driven by hand and the code caught on `localhost:8081`.
- The image builds (`docker build`); the old docker-compose stack served tokens and discovery. The k3d setup of the infrastructure repository has been run; the move of this server into its own repository (2026-12-05) was checked with `helm lint` and `helm template` only, `up.sh` was not re-run.

Not verified:

- Anything under load (throughput, the `-Xmx96m` heap cap with real traffic, several replicas).
- Device flow: not offered (it is not an allowed grant type in the client configuration).
- The native image after the later changes.
- Alternatives not measured here: Rauthy (Rust) is documented at about 35-65 MB with a small user base, far lighter, but its upstream-provider feature is marked beta and how it links an upstream login to an existing user was not found in its docs.

## License

GNU Affero General Public License v3.0 or later (AGPL-3.0-or-later), see `LICENSE`.
