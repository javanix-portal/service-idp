package com.javanix.idp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.oauth2.core.user.OAuth2UserAuthority;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Account deletion: {@link AccountDeletion}, with a local HTTP server
 * standing in for the apps. {@code app} always answers, {@code consent-app} can be switched off, {@code public-spa}
 * points at a closed port (its notice stays queued).
 */
@SpringBootTest
@AutoConfigureMockMvc
class AccountDeletionTest extends PostgresTestBase {

	private record Received(String path, String sub, JWTClaimsSet claims, String token) {
	}

	private static final ConcurrentLinkedQueue<Received> RECEIVED = new ConcurrentLinkedQueue<>();

	private static final AtomicBoolean CONSENT_DOWN = new AtomicBoolean();

	private static final HttpServer APPS;

	static {
		try {
			APPS = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			for (String path : List.of("/app", "/consent")) {
				APPS.createContext(path, (exchange) -> {
					String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
					boolean down = path.equals("/consent") && CONSENT_DOWN.get();
					if (!down) {
						String token = URLDecoder.decode(body.substring("logout_token=".length()), StandardCharsets.UTF_8);
						try {
							JWTClaimsSet claims = SignedJWT.parse(token).getJWTClaimsSet();
							RECEIVED.add(new Received(path, claims.getSubject(), claims, token));
						}
						catch (java.text.ParseException ex) {
							throw new IOException(ex);
						}
					}
					exchange.sendResponseHeaders(down ? 503 : 200, -1);
					exchange.close();
				});
			}
			APPS.start();
		}
		catch (IOException ex) {
			throw new IllegalStateException(ex);
		}
	}

	@AfterAll
	static void stop() {
		APPS.stop(0);
	}

	@DynamicPropertySource
	static void uris(DynamicPropertyRegistry registry) {
		String base = "http://127.0.0.1:" + APPS.getAddress().getPort();
		registry.add("idp.backchannel-logout-uris.app", () -> base + "/app");
		registry.add("idp.backchannel-logout-uris.consent-app", () -> base + "/consent");
		registry.add("idp.backchannel-logout-uris.public-spa", () -> "http://127.0.0.1:1/never");
	}

	@Autowired
	MockMvc mvc;

	@Autowired
	InternalUserService userService;

	@Autowired
	AccountDeletion deletion;

	@Autowired
	JdbcClient jdbc;

	private OAuth2AuthenticationToken login(int githubId) {
		Map<String, Object> attributes = Map.of("id", githubId, "login", "del-" + githubId, "name", "Del",
				"avatar_url", "https://avatars.example/" + githubId);
		DefaultOAuth2User external = new DefaultOAuth2User(List.of(new OAuth2UserAuthority(attributes)), attributes, "login");
		OAuth2User mapped = this.userService.map("github", external);
		return new OAuth2AuthenticationToken(mapped, mapped.getAuthorities(), "github");
	}

	private static MockHttpSession sessionOf(OAuth2AuthenticationToken login) {
		return sessionOf(login, new MockHttpSession());
	}

	private static MockHttpSession sessionOf(OAuth2AuthenticationToken login, MockHttpSession session) {
		session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, new SecurityContextImpl(login));
		return session;
	}

	private void giveRows(String sub) {
		for (String client : List.of("app", "consent-app")) {
			this.jdbc.sql("""
					insert into oauth2_authorization (id, registered_client_id, principal_name, authorization_grant_type, created_at)
					values (?, ?, ?, 'authorization_code', now())""")
				.param(UUID.randomUUID().toString())
				.param(client)
				.param(sub)
				.update();
			this.jdbc.sql("insert into oauth2_authorization_consent (registered_client_id, principal_name, authorities) values (?, ?, 'SCOPE_openid')")
				.param(client)
				.param(sub)
				.update();
		}
	}

	private long count(String table, String column, Object value) {
		return this.jdbc.sql("select count(*) from " + table + " where " + column + " = ?").param(value).query(Long.class).single();
	}

	private boolean userExists(String sub) {
		return count("users", "id", UUID.fromString(sub)) == 1;
	}

	private static void await(BooleanSupplier condition, String what) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("timed out waiting for " + what);
			}
			Thread.sleep(50);
		}
	}

	private static List<Received> receivedFor(String sub) {
		return RECEIVED.stream().filter((r) -> r.sub().equals(sub)).toList();
	}

	private JWTClaimsSet verified(Received received) throws Exception {
		String jwks = this.mvc.perform(get("/oauth2/jwks")).andReturn().getResponse().getContentAsString();
		SignedJWT jwt = SignedJWT.parse(received.token());
		RSAKey key = (RSAKey) JWKSet.parse(jwks).getKeyByKeyId(jwt.getHeader().getKeyID());
		assertThat(jwt.verify(new RSASSAVerifier(key))).as("signature").isTrue();
		assertThat(jwt.getHeader().getType().getType()).isEqualTo("logout+jwt");
		return jwt.getJWTClaimsSet();
	}

	@Test
	void deleteErasesTheIdentityAndTellsTheReachableClients() throws Exception {
		OAuth2AuthenticationToken login = login(7001);
		String sub = login.getName();
		giveRows(sub);

		assertThat(this.deletion.delete(UUID.fromString(sub), "http://localhost:9000")).isTrue();
		assertThat(userExists(sub)).isFalse();
		assertThat(count("credentials", "user_id", UUID.fromString(sub))).isZero();
		assertThat(count("oauth2_authorization", "principal_name", sub)).isZero();
		assertThat(count("oauth2_authorization_consent", "principal_name", sub)).isZero();

		await(() -> receivedFor(sub).size() >= 2, "the two reachable clients");
		for (Received received : receivedFor(sub)) {
			JWTClaimsSet claims = verified(received);
			assertThat(claims.getIssuer()).isEqualTo("http://localhost:9000");
			assertThat(claims.getAudience()).containsExactly(received.path().equals("/app") ? "app" : "consent-app");
			assertThat(claims.getJSONObjectClaim("events")).containsKeys(BackchannelLogout.EVENT,
					BackchannelLogout.ACCOUNT_DELETED_EVENT);
			assertThat(claims.getClaim("nonce")).isNull();
			assertThat(claims.getJWTID()).isNotBlank();
		}
		// delivered notices are gone, the unreachable client's stays queued and is counted
		await(() -> count("account_deletion_notice", "sub", UUID.fromString(sub)) == 1, "only the unreachable notice left");
		assertThat(this.jdbc.sql("select client_key from account_deletion_notice where sub = ?")
			.param(UUID.fromString(sub))
			.query(String.class)
			.single()).isEqualTo("public-spa");
		await(() -> this.jdbc.sql("select attempts from account_deletion_notice where sub = ?")
			.param(UUID.fromString(sub))
			.query(Integer.class)
			.single() >= 1, "the failed attempt to be counted");
	}

	@Test
	void otherUsersAreUntouched() throws Exception {
		OAuth2AuthenticationToken gone = login(7002);
		OAuth2AuthenticationToken kept = login(7003);
		giveRows(gone.getName());
		giveRows(kept.getName());

		this.deletion.delete(UUID.fromString(gone.getName()), "http://localhost:9000");

		assertThat(userExists(kept.getName())).isTrue();
		assertThat(count("credentials", "user_id", UUID.fromString(kept.getName()))).isEqualTo(1);
		assertThat(count("oauth2_authorization", "principal_name", kept.getName())).isEqualTo(2);
		assertThat(count("oauth2_authorization_consent", "principal_name", kept.getName())).isEqualTo(2);
		await(() -> receivedFor(gone.getName()).size() >= 2, "notices of the deleted user");
		assertThat(receivedFor(kept.getName())).isEmpty();
	}

	@Test
	void deletingTwiceQueuesNothingNew() throws Exception {
		OAuth2AuthenticationToken login = login(7004);
		UUID id = UUID.fromString(login.getName());
		assertThat(this.deletion.delete(id, "http://localhost:9000")).isTrue();
		await(() -> receivedFor(login.getName()).size() >= 2, "first notices");
		await(() -> count("account_deletion_notice", "sub", id) == 1, "delivery to finish");
		int before = receivedFor(login.getName()).size();

		assertThat(this.deletion.delete(id, "http://localhost:9000")).isFalse();
		this.deletion.deliverPending();

		assertThat(receivedFor(login.getName())).hasSize(before);
	}

	@Test
	void aClientThatIsDownGetsTheNoticeLater() throws Exception {
		CONSENT_DOWN.set(true);
		try {
			OAuth2AuthenticationToken login = login(7005);
			String sub = login.getName();
			UUID id = UUID.fromString(sub);
			this.deletion.delete(id, "http://localhost:9000");
			await(() -> receivedFor(sub).stream().anyMatch((r) -> r.path().equals("/app")), "the reachable client");
			await(() -> this.jdbc.sql("select coalesce(max(attempts), 0) from account_deletion_notice where sub = ? and client_key = 'consent-app'")
				.param(id)
				.query(Integer.class)
				.single() >= 1, "a failed attempt for the client that is down");
			assertThat(receivedFor(sub)).extracting(Received::path).doesNotContain("/consent");

			CONSENT_DOWN.set(false);
			this.deletion.deliverPending();

			await(() -> receivedFor(sub).stream().anyMatch((r) -> r.path().equals("/consent")), "the late delivery");
			await(() -> this.jdbc.sql("select count(*) from account_deletion_notice where sub = ? and client_key = 'consent-app'")
				.param(id)
				.query(Long.class)
				.single() == 0, "the delivered notice to be removed");
		}
		finally {
			CONSENT_DOWN.set(false);
		}
	}

	@Test
	void noticesOlderThanTheRetentionAreDropped() {
		UUID sub = UUID.randomUUID();
		this.jdbc.sql("insert into account_deletion_notice (sub, client_key, issuer, created_at) values (?, 'public-spa', 'http://localhost:9000', now() - interval '31 days')")
			.param(sub)
			.update();

		this.deletion.deliverPending();

		assertThat(count("account_deletion_notice", "sub", sub)).isZero();
	}

	@Test
	void aNewLoginAfterDeletionIsANewUser() throws Exception {
		OAuth2AuthenticationToken first = login(7006);
		this.deletion.delete(UUID.fromString(first.getName()), "http://localhost:9000");

		OAuth2AuthenticationToken again = login(7006);

		assertThat(again.getName()).isNotEqualTo(first.getName());
		assertThat(userExists(again.getName())).isTrue();
		await(() -> receivedFor(first.getName()).size() >= 2, "notices (so they do not leak into the next test)");
	}

}
