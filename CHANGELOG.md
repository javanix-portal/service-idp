# Changelog

The version of a release is its git tag (`vX.Y.Z`), made when the pull request of the Release button (Actions > release) is merged; write the notes under `## [Unreleased]`; the history up to `v0.1.4` is in git.

## [Unreleased]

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
