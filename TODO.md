# TODO

What is still open for the identity provider (service-idp). Ordered by when it is needed, not by size. Context and measurements are in [README.md](README.md).

## Before the first deployment (Helm / k3s stage)

- [ ] **Signing key from a Kubernetes Secret.** Boot generates an RSA signing key at every start (no `jwkSource` bean yet), so all tokens die on restart and the apps' cached JWKS goes stale. Decision: PEM from a Secret (mounted file or env) with a stable `kid`. To settle: rotation (publish old and new key in the JWKS during an overlap) and how the key is provisioned for local runs (`scripts/local/up.sh`).
- [ ] **Sessions with more than one replica.** The login and authorize flow uses the in-memory `HttpSession`, so a second replica needs sticky sessions or a shared session store (for example Spring Session JDBC). Decide, or run one replica.
- [ ] **Secrets and configuration as Kubernetes objects:** GitHub OAuth App credentials, client secrets (encoded with `{bcrypt}`), the clients list as ConfigMap, DB credentials.
- [ ] **HTTPS ingress settings:** `issuer` in the chart values (`spring.security.oauth2.authorizationserver.issuer`), `forwardHeadersStrategy: framework`, `sessionCookieSecure: true`; the GitHub OAuth App callback for the real host.
- [ ] **Probes and resources:** HTTP probe on `/.well-known/openid-configuration`; memory limit around 256 Mi; re-check `-Xmx96m` under real traffic.
- [ ] **PostgreSQL:** shared instance with a separate database and role for the IdP; backups (the `users` and `credentials` tables are the only copy of user identity); who runs Flyway and when (at startup is fine for one replica, check the multi-replica case).
- [ ] **CI:** image build and push, chart publish, dependency and image scanning exist (`.github/workflows/`); still open: a job for `./mvnw test` (needs Docker), pinning actions and base images by digest.

## Security hardening

- [ ] **Revoke authorizations when a user is disabled.** (`AccountDeletion` now erases authorizations by `principal_name`; disabling could reuse that query plus `BackchannelLogout.notifyClients`, but there is no code path that disables a user yet: it belongs to the admin tooling item.) Today `disabled_at` only blocks new logins; refresh tokens keep working until their authorization rows are deleted. Automate (delete by `principal_name`) or check the flag on refresh.
- [ ] **Admin tooling.** Disabling users and removing clients is plain SQL now. A small internal command or endpoint, with an audit trail.
- [ ] **Brute-force and rate limiting** on the token endpoint, `POST /account/erase` (it checks client secrets too) and the client secrets; secret rotation procedure for clients.
- [x] **Single logout, back-channel part (OIDC Back-Channel Logout 1.0, OP side).** On every logout that reaches `RpLogoutFilter` the IdP POSTs a signed `logout_token` to each client that has `idp.backchannel-logout-uris.<key>` configured (chart: per-client `backchannelLogoutUri`), and deletes the user's authorizations for all clients. Best effort, asynchronous, one retry. The receiving side is in `shared-java-libs` (`identity`). Remaining: ending the upstream GitHub session is not possible (GitHub may sign the user in again silently while the browser is still signed in there); the signing key is regenerated at every start, so a logout token and old hints signed before a restart do not verify against the new JWKS until the stable-key item is done; a notification lost while an app is down is not replayed (the app session then lives out its 30 days).
- [x] **RP-initiated logout works after the authorization row is gone and ends the IdP session (2026-12-06).** `RpLogoutFilter` replaces the library's `/connect/logout`: a validly signed `id_token_hint` (own keys, own issuer, one `aud` that is a registered client; expiry ignored) resolves the client, the user is redirected only to an exactly registered `post_logout_redirect_uri`, the IdP session is invalidated and the JSESSIONID cookie cleared, and that user's authorizations for that client are deleted. Any other request (bad signature, wrong issuer, unknown client, access token, garbage, no hint, unregistered or missing URI) ends the session and gets a 200 "You are signed out" page, never an error or a redirect. Follow-ups: the signing key is regenerated at every start, so after an IdP restart every old hint fails the signature check and the user sees the signed-out page instead of being returned to the app (fix with the stable signing key item); the model has no default post-logout URI, so a hint without `post_logout_redirect_uri` also gets the neutral page.
- [ ] **Claims and PII.** The `profile` scope currently returns nothing useful. Decide what the apps get (display name, avatar, login) and map it; keep PII minimal.
- [ ] **Audit log** of logins, user creation, client changes.

## Features

- [ ] **Second upstream provider (Google).** Extend the `credentials.type` CHECK with a migration, add the registration and the mapping, keep "no auto-linking" and design an explicit linking flow. The internal `sub` already makes this safe.
- [ ] **Per-app access control.** A `user_app_access` (or roles/groups) model and enforcement at the IdP: refuse to authorize a user for a client they may not use. Visibility in a launcher is not security.
- [ ] **Branding and login page.** The default Spring pages are used (consent page, etc.). Decide whether to customize, and the language.
- [ ] **Consent** is implemented and tested but off by default for first-party apps; decide per client when third parties appear.

## Integration with the apps (planned for later)

- [ ] **Account deletion, app side (the IdP side is done, `docs/account-deletion.md`).** Until this is done an app answers 2xx to the account-deleted token and keeps its data. In `shared-java-libs/identity`: `BackchannelLogoutFilter` reads the event `urn:javanix-portal:event:account-deleted` from `events` and calls a new SPI method on `PortalAccounts` (erase by IdP `sub`, idempotent, 2xx for an unknown `sub`); rwx, skills and pinmap implement it with their own erase code (the same as `DELETE /api/v1/me`) and a test each. Each app's "Delete account" flow asks for the confirmation in its own dialog (the only confirmation; the text must say the deletion is portal-wide) and then its backend calls `POST <issuer>/account/erase` (HTTP Basic with the app's client id and secret, form `id_token_hint=<the user's ID token>`; add that call to `shared-java-libs/identity`, which needs the ID token kept in the session) and sends the user's browser to the `redirect` in the JSON answer (the IdP's `idp.account-deleted-url`, which the portal must serve with a message at `#account-deleted`; set `accountDeletedUrl` in the production values). The widgets' `AccountDataSection` delete action uses that flow; the API `DELETE /me` stays the app-only erase. Each app's OpenSpec identity spec gets the requirement. Open: should the app-only delete also be offered, or only the IdP one.
- [ ] **IdP pages in ru and uk.** The signed-out page is English only (the IdP has no language handling). Choose the language from `Accept-Language` or an `ui_locales` hint, with the same wording as the apps.

- [ ] OpenSpec identity spec change in `proj-rwx` and `proj-skill`: the `oidc` credential type, and the explicit exception to "no auto-linking" (link the first `oidc` login to the existing user holding the `github` credential, by the `github_id` claim).
- [ ] Per-app OIDC client configuration: confidential client with PKCE, redirect and post-logout URIs, `standalone` vs `sso` mode, tests for both modes.
- [ ] An end-to-end test with a real app against this server (today only the IdP side is tested).
- [ ] Shared UI components live in `proj-widgets` (header, app switcher, profile menu); wire the logout to RP-initiated logout.

## Quality and operations

- [ ] **Native image:** the `native` profile exists and worked on the earlier code, but it was not rebuilt after the later changes. Re-verify before relying on it; the concrete-bean-type trap is documented in the README.
- [ ] **Test the real GitHub hop** (user info call) with a stub server such as WireMock; only the mapping after it is tested automatically.
- [ ] **Load test.** Memory behaviour was measured with 350 requests from a curl loop, not throughput or latency under concurrency.
- [ ] Optional: a Postgres-free fast test layer if the Docker-based suite gets slow.
- [ ] Optional: translate the README to Russian, if wanted.

## Decisions to revisit only if needed

- **Drop the per-app server-side sessions (stateless apps, tokens only)?** Considered 2026-12-11, current answer: no, keep ADR-0011 (Spring Session JDBC, 30 days rolling, confidential clients). Everything is a subdomain of one portal domain, PWA + offline, SSO through this IdP. Reasons:
  - Offline outlives a 15 min access token. Returning online needs a refresh; the default refresh token lifetime of Spring Authorization Server (about 1 h, not verified in our config; `access-token-time-to-live` is commented out in `deploy/chart/values.yaml`) would force a re-login with an unsent outbox. To match today's 30 days the refresh token must live 30 days, which is state at the IdP (`oauth2_authorization`), so the state only moves here.
  - Refresh token rotation breaks parallel requests and tabs (the "refresh problem" that made ADR-0004 lose). Needs a BFF with a lock or a grace period at the IdP.
  - PWA OS widgets refresh from the service worker when the app is closed; short tokens mean frequent 401. A 30-day session cookie is easier.
  - Local JWT validation by the apps needs the stable signing key (first item of this file); today every IdP restart invalidates all tokens.
  - Revocation is already weak (see "Revoke authorizations when a user is disabled"); long tokens without sessions make it weaker.
  - A shared cookie on the parent domain widens the XSS and subdomain-takeover blast radius; per-app cookies keep it small.
  - The IdP's own SSO session stays in any variant.
  - The benefit is small: one VPS, no HA, so horizontal scaling is not needed.
  - If revisited, the path is: stable signing key; refresh token 30 days; BFF with an encrypted cookie (access + refresh) and a refresh lock; one 401 interceptor in each PWA (keep the outbox, re-login, flush). Write an ADR superseding ADR-0011 first. Also decide what to measure: real token TTLs in the running IdP.

- Footprint: the tuned JVM is about 155 MB RSS (idle) and the image 103 MB. Rauthy (Rust) is documented at 35-65 MB but was not evaluated beyond its documentation, and its multi-provider linking and per-client access features were not confirmed.
- The `jlink` image costs about 8 MB more RSS than the stock alpine JRE in exchange for 160 MB less image; switching back is one line in the Dockerfile.
