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

- [ ] **Revoke authorizations when a user is disabled.** Today `disabled_at` only blocks new logins; refresh tokens keep working until their authorization rows are deleted. Automate (delete by `principal_name`) or check the flag on refresh.
- [ ] **Admin tooling.** Disabling users and removing clients is plain SQL now. A small internal command or endpoint, with an audit trail.
- [ ] **Brute-force and rate limiting** on the token endpoint and the client secrets; secret rotation procedure for clients.
- [ ] **Single logout.** RP-initiated logout works (tested). Back-channel logout to the apps, and ending the IdP session, are not implemented.
- [ ] **RP-initiated logout must work after the authorization row is gone, and must end the IdP session (proj-rwx, 2026-12-02; blocks proj-rwx's first deploy).** An app keeps its own session for 30 days and sends the user to `/connect/logout` with `id_token_hint` (the app stored the ID token at login) and `post_logout_redirect_uri`. Two problems today: (1) `AuthorizationCleanup` deletes `oauth2_authorization` rows after about a day and the end-session endpoint resolves the hint through them, so a user logging out of an older app session can land on an error page instead of being returned to the app; accept a validly signed but expired/unknown-authorization hint (verify signature and `aud`, then use the registered client's post-logout URI), or keep logout lookups independent of the cleanup; (2) the IdP does not end its own login session on logout, so on a shared device the next sign-in to any app is silent. Required behaviour: logout ends the IdP session, redirects to a registered `post_logout_redirect_uri`, never shows an error page for a stale hint. Add tests for both.
- [ ] **Claims and PII.** The `profile` scope currently returns nothing useful. Decide what the apps get (display name, avatar, login) and map it; keep PII minimal.
- [ ] **Audit log** of logins, user creation, client changes.

## Features

- [ ] **Second upstream provider (Google).** Extend the `credentials.type` CHECK with a migration, add the registration and the mapping, keep "no auto-linking" and design an explicit linking flow. The internal `sub` already makes this safe.
- [ ] **Per-app access control.** A `user_app_access` (or roles/groups) model and enforcement at the IdP: refuse to authorize a user for a client they may not use. Visibility in a launcher is not security.
- [ ] **Branding and login page.** The default Spring pages are used (consent page, etc.). Decide whether to customize, and the language.
- [ ] **Consent** is implemented and tested but off by default for first-party apps; decide per client when third parties appear.

## Integration with the apps (planned for later)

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

- Footprint: the tuned JVM is about 155 MB RSS (idle) and the image 103 MB. Rauthy (Rust) is documented at 35-65 MB but was not evaluated beyond its documentation, and its multi-provider linking and per-client access features were not confirmed.
- The `jlink` image costs about 8 MB more RSS than the stock alpine JRE in exchange for 160 MB less image; switching back is one line in the Dockerfile.
