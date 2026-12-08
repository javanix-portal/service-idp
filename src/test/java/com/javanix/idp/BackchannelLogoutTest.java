package com.javanix.idp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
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
import org.springframework.security.oauth2.server.authorization.client.InMemoryRegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;


/**
 * Back-channel logout, the OP side: the real logout endpoint, a local HTTP server standing in for the apps. The client
 * {@code app} and {@code consent-app} point at it, {@code public-spa} at a closed port, {@code machine} has no URI.
 */
@SpringBootTest
@AutoConfigureMockMvc
class BackchannelLogoutTest extends PostgresTestBase {

	private record Received(String path, String contentType, String body) {
	}

	private static final BlockingQueue<Received> RECEIVED = new LinkedBlockingQueue<>();

	private static final HttpServer APPS;

	static {
		try {
			APPS = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			for (String path : List.of("/app", "/consent")) {
				APPS.createContext(path, (exchange) -> {
					String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
					RECEIVED.add(new Received(path, exchange.getRequestHeaders().getFirst("Content-Type"), body));
					exchange.sendResponseHeaders(200, -1);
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
	JdbcClient jdbc;

	@Autowired
	JWKSource<SecurityContext> jwkSource;

	private OAuth2AuthenticationToken login(int githubId) {
		Map<String, Object> attributes = Map.of("id", githubId, "login", "bcl-" + githubId, "name", "Bcl",
				"avatar_url", "https://avatars.example/" + githubId);
		DefaultOAuth2User external = new DefaultOAuth2User(List.of(new OAuth2UserAuthority(attributes)), attributes, "login");
		OAuth2User mapped = this.userService.map("github", external);
		return new OAuth2AuthenticationToken(mapped, mapped.getAuthorities(), "github");
	}

	private static MockHttpSession sessionOf(OAuth2AuthenticationToken login) {
		MockHttpSession session = new MockHttpSession();
		session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, new SecurityContextImpl(login));
		return session;
	}

	/** The token's claims, after its signature verified against the keys the server publishes at /oauth2/jwks. */
	private JWTClaimsSet verified(String token) throws Exception {
		String jwks = this.mvc.perform(get("/oauth2/jwks")).andReturn().getResponse().getContentAsString();
		SignedJWT jwt = SignedJWT.parse(token);
		RSAKey key = (RSAKey) parse(jwks).getKeyByKeyId(jwt.getHeader().getKeyID());
		assertThat(jwt.verify(new RSASSAVerifier(key))).as("signature").isTrue();
		assertThat(jwt.getHeader().getAlgorithm()).isEqualTo(JWSAlgorithm.RS256);
		assertThat(jwt.getHeader().getType()).isEqualTo(new JOSEObjectType("logout+jwt"));
		return jwt.getJWTClaimsSet();
	}

	private static JWKSet parse(String json) throws ParseException {
		return JWKSet.parse(json);
	}

	private static String logoutToken(Received received) {
		assertThat(received.body()).startsWith("logout_token=");
		return URLDecoder.decode(received.body().substring("logout_token=".length()), StandardCharsets.UTF_8);
	}

	@Test
	void signOutPostsASignedLogoutTokenToEveryConfiguredClientAndIgnoresTheUnreachableOne() throws Exception {
		OAuth2AuthenticationToken login = login(9001);
		String sub = login.getName();
		RECEIVED.clear();

		var result = this.mvc.perform(get("/connect/logout").session(sessionOf(login))).andReturn();
		assertThat(result.getResponse().getStatus()).isEqualTo(200);
		assertThat(result.getResponse().getContentAsString()).contains("You are signed out");

		List<Received> got = new ArrayList<>();
		got.add(RECEIVED.poll(10, TimeUnit.SECONDS));
		got.add(RECEIVED.poll(10, TimeUnit.SECONDS));
		assertThat(got).doesNotContainNull();
		assertThat(got).extracting(Received::path).containsExactlyInAnyOrder("/app", "/consent");
		assertThat(RECEIVED.poll(500, TimeUnit.MILLISECONDS)).as("only the two configured, reachable clients").isNull();

		for (Received received : got) {
			assertThat(received.contentType()).startsWith("application/x-www-form-urlencoded");
			String token = logoutToken(received);
			JWTClaimsSet claims = verified(token);
			assertThat(claims.getIssuer()).isEqualTo("http://localhost:9000");
			assertThat(claims.getSubject()).isEqualTo(sub);
			assertThat(claims.getAudience()).containsExactly(received.path().equals("/app") ? "app" : "consent-app");
			assertThat(claims.getJWTID()).isNotBlank();
			assertThat(claims.getIssueTime()).isNotNull();
			assertThat(claims.getExpirationTime()).isAfter(claims.getIssueTime());
			assertThat(claims.getJSONObjectClaim("events")).containsKey("http://schemas.openid.net/event/backchannel-logout");
			assertThat(claims.getClaim("nonce")).isNull();
		}
	}

	@Test
	void signOutDeletesTheUsersAuthorizationsOfEveryClient() throws Exception {
		OAuth2AuthenticationToken login = login(9002);
		String sub = login.getName();
		for (String registered : List.of("app", "consent-app")) {
			this.jdbc.sql("""
					insert into oauth2_authorization (id, registered_client_id, principal_name, authorization_grant_type, created_at)
					values (?, ?, ?, 'authorization_code', now())""")
				.param(java.util.UUID.randomUUID().toString())
				.param(registered)
				.param(sub)
				.update();
		}
		RECEIVED.clear();
		this.mvc.perform(get("/connect/logout").session(sessionOf(login))).andReturn();
		// the notifications are asynchronous: wait for them so they do not leak into the next test
		assertThat(RECEIVED.poll(10, TimeUnit.SECONDS)).isNotNull();
		assertThat(RECEIVED.poll(10, TimeUnit.SECONDS)).isNotNull();
		assertThat(this.jdbc.sql("select count(*) from oauth2_authorization where principal_name = ?")
			.param(sub)
			.query(Long.class)
			.single()).isZero();
	}

	@Test
	void anonymousLogoutWithoutAHintSendsNothing() throws Exception {
		RECEIVED.clear();
		this.mvc.perform(get("/connect/logout")).andReturn();
		assertThat(RECEIVED.poll(500, TimeUnit.MILLISECONDS)).isNull();
	}

	@Test
	void clientsWithoutAUriAreNeverContacted() throws Exception {
		RegisteredClient quiet = RegisteredClient.withId("quiet")
			.clientId("quiet")
			.authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS)
			.build();
		BackchannelLogout sender = new BackchannelLogout(new InMemoryRegisteredClientRepository(quiet), Map.of(), this.jwkSource);
		RECEIVED.clear();
		sender.notifyClients("someone", "http://localhost:9000");
		assertThat(RECEIVED.poll(500, TimeUnit.MILLISECONDS)).isNull();
	}

	@Test
	void aConfiguredUriMustBeHttpWithAHost() {
		for (String bad : List.of("ftp://x.example/", "/relative", "http:///nohost", "not a uri")) {
			org.assertj.core.api.Assertions.assertThatThrownBy(() -> BackchannelLogout.validated("app", bad))
				.isInstanceOf(IllegalStateException.class);
		}
		assertThat(BackchannelLogout.validated("app", "http://app.app.svc.cluster.local/x")).isNotNull();
	}

}
