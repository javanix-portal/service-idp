# Account deletion (GDPR erasure)

Decided 2026-12-11 (owner). The IdP holds the identity (`users`, `credentials` with the GitHub id, `oauth2_authorization`, `oauth2_authorization_consent`); each app holds the user's data under the same `sub`. Deleting an account must erase both. Status: the IdP side is implemented (including the server-to-server erase call); the app-side receivers are open (see `TODO.md`).

## Decisions

0. **Update 2026-12-12 (revised the same day): the apps' dialog is the only confirmation, and the erase is a server-to-server POST, not a GET.** A state-changing GET with the ID token in a URL was rejected (the token ends up in logs, history and referrers, and a link or image could trigger it). Contract of `POST <issuer>/account/erase`, made by an app's backend (a confidential client) after its user confirmed in the app's own dialog:
   - **Client authentication:** HTTP Basic (`Authorization: Basic base64(client_id:client_secret)`, `client_secret_basic` only, id and secret form-urlencoded before the Base64 as RFC 6749 says), checked against the registered clients with the same password encoder as the token endpoint (bcrypt-encoded secrets). Missing or wrong credentials, an unknown client, a client without a secret or without `client_secret_basic`: `401`, `WWW-Authenticate: Basic`, nothing deleted.
   - **Body:** `Content-Type: application/x-www-form-urlencoded`, one field `id_token_hint=<the user's ID token>`. A hint in the URL is not read. The hint must verify exactly like the logout hint (`IdTokenHint`: our signature, our issuer, an ID token and not an access token, expiry ignored) and its single `aud` must equal the authenticated `client_id` (an app can erase only with a hint issued to itself). Otherwise `400` (`{"error":"invalid_request"}`), nothing deleted. The `sub` must be a UUID.
   - **Effect:** the existing `AccountDeletion` (user, credentials, authorizations, consents, queued notices, back-channel events), see point 3 and 5.
   - **Answer:** `200`, `Content-Type: application/json`, `Cache-Control: no-store`, body `{"redirect":"<idp.account-deleted-url>"}`, or `{"redirect":null}` when the property is unset. Only the configured value is ever returned (validated http(s) URL), never a request value. The app sends the user's browser to `redirect`. Idempotent: a valid hint for an already erased user gives the same `200` and queues nothing.
   - **No session, no CSRF:** the call needs no browser session and no CSRF token; the client's Basic credentials are the proof, which a cross-site browser cannot send. It runs in its own filter chain (`SecurityConfig.accountEraseChain`: only `POST /account/erase`, stateless, CSRF off, permitAll); nothing else is loosened. Neither the token nor the secret is logged.
   - **Not rate limited** (see the brute-force item in `TODO.md`: it covers the token endpoint and this one).
   - **Stale IdP sessions.** The erase does not end the user's browser session at the IdP (the call comes from a backend, not the browser). So `StaleSessionGuard` runs in the authorization-server chain and the login chain right after the security context is loaded: if the session principal's `users` row is gone (one primary-key lookup, only for requests that carry a session login) the session is invalidated and the request continues anonymous, so the login starts again. No token or code is issued for an erased `sub`, and nothing recreates the user silently. If the user then signs in with GitHub again, that is a new user with a new `sub` (point 7).
1. **No browser fallback (owner decision 2026-12-12).** There is no deletion page at the IdP: no `GET/POST /account/delete`, no confirmation or done page. The only path is the server-to-server `POST /account/erase` after the app's own confirmation dialog (point 0). It is allowed because it needs a hint of the user's own sign-in at that very client, not only the client's credentials; a client-credentials token alone would let a compromised app delete any user and stays rejected. The apps' confirmations must say the deletion is portal-wide (RWX, Skill Tree, Pin-map and the sign-in record, irreversible) and offer their data export first. `/account/delete` is now an unknown path of the login chain.
2. **Reachability.** Deletion is reachable from each app's own "Delete account" flow only: the app's backend calls `POST /account/erase` (point 0). The portal's Privacy Policy states that deleting an account in an app also deletes the portal identity (and with it the data in the other apps). An app's own `DELETE /api/v1/me` stays as the app-only erase and is what the account-deleted event triggers in the apps.
3. **What the IdP erases, in one transaction:** the user's `oauth2_authorization` rows (refresh tokens, codes), `oauth2_authorization_consent` rows, `credentials` (the GitHub id) and the `users` row. Idempotent: deleting a user that is gone changes nothing and queues nothing.
4. **Audit without personal data:** the Micrometer counter `idp.accounts.deleted` and one log line with the number of queued notices. No id, login or address is logged or kept.
5. **How the apps learn of it: the existing back-channel logout, extended.** Every client with a back-channel URI (`idp.backchannel-logout-uris.<key>`) gets a signed token on the same URL, with `events` holding both `http://schemas.openid.net/event/backchannel-logout` and `urn:javanix-portal:event:account-deleted`, `sub` the deleted internal id. A receiver that only knows logout still ends the sessions and answers 2xx (the apps' `BackchannelLogoutFilter` already accepts the token); a receiver that knows the new event also erases the user's data keyed by `sub`. No new URL, no new configuration.
6. **Ordering and failure handling.** The identity is erased first and the notices are queued in the same transaction (table `account_deletion_notice`, one row per user and client, with the issuer the token must carry). Delivery starts at once in the background and the job `AccountDeletion.scheduled` retries every 5 minutes (3 s timeout per request, no backoff: one VPS, a handful of rows) until the client answers 2xx; the row is then deleted. A client that is down during a rollout therefore still learns of it. A row older than 30 days is dropped, and a warning naming the client key is logged for each (see "What the 30 days mean"). Several replicas are safe: delivery is idempotent for the receiver, a row is deleted by its key. The receiver must answer 2xx for a `sub` it does not know. The notice row holds only the deleted random id (no longer linked to a person), the issuer and a counter; it disappears after delivery.
7. **What `sub` means afterwards.** Ids are random UUIDs and are never reused. The same person signing in with GitHub again gets a new `users` row and a new `sub`, an empty account in every app. Nothing is auto-linked to the deleted one.

## Flow

```
app dialog confirmed  ->  app backend: POST <issuer>/account/erase  (Basic client auth, id_token_hint in the body)
                           valid: erase now (below) -> 200 {"redirect": idp.account-deleted-url | null}
                           app sends the browser to `redirect`;  the IdP browser session, if any, is dropped
                           by StaleSessionGuard at its next request (login starts again)
erase                  ->  one transaction: erase identity + queue one notice per client
background             ->  POST logout_token (backchannel-logout + account-deleted) to each client
                           2xx: notice removed;  otherwise: retry in 5 minutes, up to 30 days
app receiver           ->  end sessions of `sub`, erase the user's data (idempotent), answer 2xx
```

## What the 30 days mean

A notice is retried every 5 minutes. A temporary outage, a rollout or a restart is therefore harmless: the app gets the notice as soon as it is reachable again. Only an app that is unreachable for 30 days in a row misses it. Then the IdP logs a warning `Dropped an account deletion notice for client <key> ...` and that app's data for that user needs manual removal. The log line deliberately has no user id (the notice row held only the random id, and it is gone); the owner finds the user by what the app still has, for example accounts whose `sub` no longer exists at the IdP. Accepted by the owner on 2026-12-11.

## Limits

- The signed-out page is English only (the IdP has no language handling).
- An app that has not implemented the account-deleted event answers 2xx to the token and keeps its data; the IdP cannot tell. Until each app implements it (`TODO.md`), erasing at the IdP does not erase app data.
- Backups: erased rows stay in database backups until those expire; the Privacy Policy says backups are overwritten in their normal cycle.
