# Portal identity provider

Spring Authorization Server with GitHub upstream login and stable internal user IDs. PostgreSQL uses JDBC;
this service does not use JPA. Exact versions are defined by pom.xml and the build images.

```bash
./mvnw test                    # Docker required for Testcontainers
./mvnw -Pjvm-aot package
../infrastructure/scripts/local/up.sh
../infrastructure/scripts/local/redeploy.sh idp
```

Local setup and GitHub OAuth credentials: [platform lifecycle](https://github.com/javanix-portal/infrastructure/blob/main/docs/runbooks/infrastructure.md).
The server is available locally at http://localhost:9000. It can start without real GitHub credentials,
but the browser login cannot complete. Namespace idp; image/chart/release auth-server.

| Document | Purpose |
|---|---|
| [Configuration](docs/configuration.md) | Properties, client registration, token behaviour and identity model |
| [Operations](docs/operations.md) | Probes, disabling users, releases and smoke checks |
| [Account deletion](docs/account-deletion.md) | Server-to-server erase protocol and delivery guarantees |
| [Footprint](docs/footprint.md) | Historical measurements, tuning limits and native-image experiments |
| [TODO](TODO.md) | Open work and production readiness |
| [Contributor instructions](CLAUDE.md) | Code-specific AOT/security constraints |

[Shared portal documentation](https://github.com/javanix-portal/infrastructure/blob/main/docs/README.md).
License: GNU AGPL v3 or later; see [LICENSE](LICENSE).
