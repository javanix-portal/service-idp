# Historical footprint experiments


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
