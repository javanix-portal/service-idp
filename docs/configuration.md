# IdP configuration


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
    example-app:                                  # internal id
      registration:
        client-id: example-app
        client-secret: "{bcrypt}$2a$10$..."       # encoded with an id prefix; leave out for a public client
        client-authentication-methods: client_secret_basic   # none for a public client
        authorization-grant-types: authorization_code,refresh_token   # or client_credentials
        redirect-uris: https://app.example.com/api/v1/auth/oidc/callback
        post-logout-redirect-uris: https://app.example.com/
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


## Identity model


- Separate security chains cover authorization-server endpoints (OIDC enabled, RP-initiated logout) a login chain (`oauth2Login`, GitHub), management and account-erasure endpoints. A browser without a session is redirected to GitHub.
- In-memory `RegisteredClientRepository`, JDBC `OAuth2AuthorizationService` and `OAuth2AuthorizationConsentService`. `V1__init.sql` holds all tables (subsequent migrations are listed in src/main/resources/db/migration): Spring's schema adapted for Postgres (`blob` -> `text`, `timestamp` -> `timestamptz`) plus the users tables.
- Internal users (`UserDirectory`, `InternalUserService`): the first login through an upstream provider creates a row in `users` (id and timestamps only, plus `disabled_at`) and one in `credentials` (`type`, `external_id`, unique per pair; `type` is CHECK-limited to `github`, extend it with a migration when a provider is added). The principal handed to the Authorization Server is named by the internal id, so the issued token `sub` is the internal UUID. A disabled user cannot log in (`access_denied`). No auto-linking between credential types.
- `github_id` claim: the immutable numeric GitHub id is added to access and ID tokens (`OAuth2TokenCustomizer`), the key an app uses to link an `oidc` login to an existing `github` credential.
- Config-driven clients through Boot's `spring.security.oauth2.authorizationserver.client.*` properties, held in memory (`SecurityConfig.registeredClientRepository`).
- RP-initiated logout (`RpLogoutFilter`, `/connect/logout`, GET and POST), in place of the library's endpoint (which finds the hint through `oauth2_authorization` rows and answers 400 once cleanup has deleted them). The `id_token_hint` is trusted only if its signature verifies against this server's keys, the issuer is this server and `aud` is exactly one registered client (an access token, recognised by its `scope` claim, is refused); expiry is ignored. The client comes from `aud`; the redirect goes only to a `post-logout-redirect-uris` entry of that client (exact match, `state` echoed). Every request to the endpoint invalidates the IdP's own session and clears `JSESSIONID`; a valid hint also deletes that user's authorizations for that client. Everything else (invalid hint, no hint, unregistered or missing URI) gets a 200 page "You are signed out" with no redirect. Like any RP-initiated logout it can be triggered cross-site (it only signs out). The IdP session ends, but the upstream GitHub session does not. Hints signed by an earlier key (the key is regenerated at each start) count as invalid.
- Back-channel logout (OIDC Back-Channel Logout 1.0, OP side, `BackchannelLogout`): on a logout with a known user (the IdP session's principal, else the hint's subject for a registered client) the server deletes that user's authorizations for all clients and POSTs `logout_token=<jwt>` (`application/x-www-form-urlencoded`) to every client with `idp.backchannel-logout-uris.<key>`. Asynchronous and best effort (3 s timeouts, one retry, a warning on failure, nothing is replayed). The token is signed RS256 with the server's key (verify against `/oauth2/jwks`), header `typ: logout+jwt`, claims `iss`, `aud` (client id), `iat`, `exp` (+2 min), `jti`, `sub` (the same internal id as in the ID token) and `events` with `http://schemas.openid.net/event/backchannel-logout`, no `nonce`. All configured clients are told, because the server does not know which apps hold a session; a receiver without a session for `sub` should answer 2xx anyway. The receiver's endpoint must be reachable from the IdP pod (in-cluster address, NetworkPolicy of the app).
- Account deletion (`AccountEraseFilter`, `AccountDeletion`, design in [docs/account-deletion.md](account-deletion.md)): the only way is the server-to-server `POST /account/erase` (below), which erases the user's authorizations, consents, credentials and user row in one transaction and queues a notice per client with a back-channel URI (`account_deletion_notice`). The notice is the back-channel logout token with the extra event `urn:javanix-portal:event:account-deleted` (so a receiver that only knows logout still ends sessions and answers 2xx), retried every 5 minutes until 2xx, dropped after 30 days. The receiving app must erase that `sub`'s data and answer 2xx for an unknown `sub`. The counter `idp.accounts.deleted` is the only audit record; the ids are never reused and a new GitHub login makes a new user. An app backend erases a user after its own confirmation dialog with `POST <issuer>/account/erase` (`AccountEraseFilter`, own filter chain: no login session, no CSRF token): HTTP Basic with the app's `client_id`/`client_secret` (`client_secret_basic`, checked against the registered clients), form body `id_token_hint=<ID token>` (the logout rules, `IdTokenHint`, and its single `aud` must be that client). Answer 200 `application/json` `{"redirect":"<idp.account-deleted-url>"}` (`null` when unset), `Cache-Control: no-store`; repeated calls give the same answer and queue nothing; 401 with `WWW-Authenticate: Basic` for bad client authentication, 400 for a bad hint or another client's `aud`, nothing deleted in both cases. The app sends its user's browser to the `redirect`. The erase does not end the user's browser session at the IdP; `StaleSessionGuard` (login chain and authorization endpoints) drops a session whose `users` row is gone, so the login starts again and no token is issued for the erased `sub`. There is no browser page for deletion: `/account/delete` is not a route and behaves like any unknown authenticated path.
- Cleanup of expired authorizations (`AuthorizationCleanup`; `oauth2_authorization.created_at` is our addition to Spring's table): the Authorization Server never deletes them. A row goes when its newest timestamp (creation or any token expiry) is older than the retention; abandoned logins that never got a token are included.
