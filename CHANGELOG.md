# Changelog

The version of a release is its git tag (`vX.Y.Z`), made when the pull request of the Release button (Actions > release) is merged; write the notes under `## [Unreleased]`; the history up to `v0.1.4` is in git.

## [Unreleased]

- Account deletion with one confirmation, server to server: `POST /account/erase` (an app backend, HTTP Basic with its `client_id` and `client_secret`, form body `id_token_hint=<ID token>`; the hint must verify like the logout hint (our keys and issuer, an ID token, expiry ignored) and its single `aud` must be the authenticated client) erases the user named by `sub` and answers 200 JSON `{"redirect":"<idp.account-deleted-url>"}` (`null` when unset; chart `accountDeletedUrl`), `Cache-Control: no-store`. Idempotent for an already erased user; 401 (`WWW-Authenticate: Basic`) for bad client authentication, 400 for a bad hint or an `aud` of another client, nothing deleted in both cases. It has its own filter chain: no login session, no CSRF token; nothing else is loosened. There is deliberately no deletion by GET and no token in a URL. The hint check moved from `RpLogoutFilter` into the shared `IdTokenHint`; logout behaviour is unchanged.
- Removed the browser fallback for account deletion before it was released: no `GET/POST /account/delete`, no confirmation or done page; the only deletion path is `POST /account/erase`.
- A login session whose user no longer exists (for example after `/account/erase`, which cannot end the browser session) is invalidated in the login chain and on authorization requests, and the login starts again, so no token is issued for an erased `sub` (`StaleSessionGuard`).

- Account deletion (GDPR erasure): `POST /account/erase` (server to server, see above) erases the user's authorizations, consents, credentials and user row in one transaction and queues one `account_deletion_notice` per client (migration `V2`). The notice is a back-channel logout token that also carries the event `urn:javanix-portal:event:account-deleted`, retried every 5 minutes until the client answers 2xx (dropped after 30 days). Counter `idp.accounts.deleted`. A dropped notice logs a warning with the client key. Design: `docs/account-deletion.md`.

## [0.1.9] (2026-12-11)

- No changes were recorded for this release.

## [0.1.8] (2026-12-11)

- No changes were recorded for this release.

## [0.1.7] (2026-12-11)

- No changes were recorded for this release.

## [0.1.6]

### Added
- **OIDC Back-Channel Logout (OP side).** Signing out at the IdP now ends the apps' own sessions too. On every request to `/connect/logout` with a known user (the IdP session's principal, else the verified hint of a registered client) the IdP POSTs `logout_token=<jwt>` (form-encoded) to the back-channel logout URI of every client that has one, asynchronously with 3 s timeouts and one retry; a failing or unreachable client only logs a warning (client key and status). The token is an RS256 JWT with header `typ: logout+jwt` and the claims `iss`, `aud` (the client id), `iat`, `exp` (2 minutes), `jti`, `sub`, `events` (`{"http://schemas.openid.net/event/backchannel-logout": {}}`), no `nonce`. Every configured client is told because the IdP does not know which apps hold a session (authorization rows are purged after a day).
- Configuration: `idp.backchannel-logout-uris.<clientKey>` (http or https with a host, else startup fails); chart: `clients.<key>.backchannelLogoutUri`, set in `deploy/local/values-local.yaml` for rwx, skills and pinmap to their in-cluster addresses.

### Changed
- Logout deletes the user's authorizations for **all** clients (it was the initiating client only), and it does so for the IdP session's user even without a valid hint. A hint still counts only when it names a registered client.

## [0.1.5]

### Fixed
- Sign out (`/connect/logout`, RP-initiated logout): it no longer answers a bare 400. A new `RpLogoutFilter` accepts an `id_token_hint` that is validly signed by the IdP's own keys (issuer and a single `aud` of a registered client checked, no `scope` claim so access tokens are refused) even when it has expired and its `oauth2_authorization` row is long gone (the rows are deleted after about a day, the apps keep their own session for 30 days), and sends the browser to the `post_logout_redirect_uri` only when it is exactly one registered for that client (`state` is returned as before). Before, a user signing out of an older app session landed on an error page instead of back in the app.
- The IdP's own login session now ends on every logout (the HTTP session is invalidated and `JSESSIONID` cleared), so the next authorization asks for a login again. The authorizations (codes, refresh tokens) of that user and client that still exist are removed on a valid hint.

### Changed
- Whatever cannot be trusted (bad or foreign signature, wrong issuer, unknown `aud`, an access token, garbage, no hint, an unregistered or missing `post_logout_redirect_uri`) gets a short 200 "You are signed out" page: no redirect, no error page, no detail. The IdP session still ends.

### Known limits
- The signing key is still generated at every start, so after a restart or redeploy the old hints fail the signature check and those users see the signed-out page instead of being returned to the app (open item in `TODO.md`: a stable signing key).
- The client registration has no default post-logout URI: a valid hint without `post_logout_redirect_uri` gets the signed-out page. The session of the upstream GitHub login is not ended, and back-channel logout is not implemented.

### Documentation
- `README.md`, `CLAUDE.md` and `TODO.md` describe the logout filter; the logout item of `TODO.md` is ticked and the single logout item reworded to what remains. 30 tests (8 new or changed in `AuthorizationFlowTest`).
