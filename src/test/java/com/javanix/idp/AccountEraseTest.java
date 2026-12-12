package com.javanix.idp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.oauth2.core.user.OAuth2UserAuthority;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * {@code POST /account/erase}: Basic client authentication, hint with the client as audience, idempotent erase, the
 * redirect JSON. The {@code public-spa} client has an unreachable back-channel URI, so its notice stays queued and shows
 * whether a call queued anything. Also: the removed browser path, and a stale session of an erased user is dropped.
 */
@SpringBootTest
@AutoConfigureMockMvc
class AccountEraseTest extends PostgresTestBase {

	static final String TARGET = "https://portal.example/#account-deleted";

	static final String ISSUER = "http://localhost:9000";

	@DynamicPropertySource
	static void properties(DynamicPropertyRegistry registry) {
		registry.add("idp.account-deleted-url", () -> TARGET);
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
		Map<String, Object> attributes = Map.of("id", githubId, "login", "erase-" + githubId);
		DefaultOAuth2User external = new DefaultOAuth2User(List.of(new OAuth2UserAuthority(attributes)), attributes, "login");
		OAuth2User mapped = this.userService.map("github", external);
		return new OAuth2AuthenticationToken(mapped, mapped.getAuthorities(), "github");
	}

	private String hint(JWKSource<SecurityContext> keys, String issuer, String aud, String sub, String scope) {
		Instant past = Instant.now().minusSeconds(86_400);
		JwtClaimsSet.Builder claims = JwtClaimsSet.builder()
			.issuer(issuer)
			.subject(sub)
			.audience(List.of(aud))
			.issuedAt(past.minusSeconds(300))
			.expiresAt(past); // expired on purpose: expiry is ignored
		if (scope != null) {
			claims.claim("scope", scope);
		}
		return new NimbusJwtEncoder(keys)
			.encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).build(), claims.build()))
			.getTokenValue();
	}

	private String validHint(String sub) {
		return hint(this.jwkSource, ISSUER, "app", sub, null);
	}

	private static String basic(String id, String secret) {
		return "Basic " + Base64.getEncoder().encodeToString((id + ":" + secret).getBytes(StandardCharsets.UTF_8));
	}

	private MockHttpServletResponse erase(String authorization, String hint) throws Exception {
		MockHttpServletRequestBuilder request = post("/account/erase").contentType(MediaType.APPLICATION_FORM_URLENCODED);
		if (authorization != null) {
			request.header("Authorization", authorization);
		}
		if (hint != null) {
			request.param("id_token_hint", hint);
		}
		// no session, no CSRF token on purpose
		return this.mvc.perform(request).andReturn().getResponse();
	}

	private MockHttpServletResponse erase(String hint) throws Exception {
		return erase(basic("app", "app-secret"), hint);
	}

	private boolean userExists(String sub) {
		return count("users", "id", UUID.fromString(sub)) == 1;
	}

	private long count(String table, String column, Object value) {
		return this.jdbc.sql("select count(*) from " + table + " where " + column + " = ?").param(value).query(Long.class).single();
	}

	private void authorization(String sub) {
		this.jdbc.sql("""
				insert into oauth2_authorization (id, registered_client_id, principal_name, authorization_grant_type, created_at)
				values (?, 'app', ?, 'authorization_code', now())""").param(UUID.randomUUID().toString()).param(sub).update();
	}

	private static MockHttpSession sessionOf(OAuth2AuthenticationToken login) {
		MockHttpSession session = new MockHttpSession();
		session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, new SecurityContextImpl(login));
		return session;
	}

	@Test
	void aGoodCallErasesAndAnswersTheRedirectJson() throws Exception {
		OAuth2AuthenticationToken user = login(8001);
		String other = login(8002).getName();
		String sub = user.getName();
		authorization(sub);

		MockHttpServletResponse response = erase(validHint(sub));

		assertThat(response.getStatus()).isEqualTo(200);
		assertThat(response.getContentType()).startsWith("application/json");
		assertThat(response.getHeader("Cache-Control")).contains("no-store");
		assertThat(response.getContentAsString()).isEqualTo("{\"redirect\":\"" + TARGET + "\"}");
		assertThat(userExists(sub)).isFalse();
		assertThat(count("credentials", "user_id", UUID.fromString(sub))).isZero();
		assertThat(count("oauth2_authorization", "principal_name", sub)).isZero();
		assertThat(count("account_deletion_notice", "sub", UUID.fromString(sub))).isPositive();
		assertThat(userExists(other)).isTrue();
	}

	@Test
	void aSecondCallIsTheSameAnswerAndQueuesNothingNew() throws Exception {
		String sub = login(8003).getName();
		String hint = validHint(sub);
		erase(hint);
		long notices = count("account_deletion_notice", "sub", UUID.fromString(sub));
		assertThat(notices).isPositive();

		MockHttpServletResponse second = erase(hint);

		assertThat(second.getStatus()).isEqualTo(200);
		assertThat(second.getContentAsString()).isEqualTo("{\"redirect\":\"" + TARGET + "\"}");
		assertThat(count("account_deletion_notice", "sub", UUID.fromString(sub))).isEqualTo(notices);
	}

	@Test
	void badOrMissingClientAuthenticationIs401AndNothingIsDeleted() throws Exception {
		String sub = login(8004).getName();
		String hint = validHint(sub);

		List<MockHttpServletResponse> responses = List.of(erase(basic("app", "wrong"), hint),
				erase(basic("nobody", "app-secret"), hint), erase(null, hint), erase("Bearer abc", hint),
				erase("Basic !!!not-base64", hint), erase(basic("public-spa", ""), hint),
				erase(basic("app", ""), hint));

		for (MockHttpServletResponse response : responses) {
			assertThat(response.getStatus()).isEqualTo(401);
			assertThat(response.getHeader("WWW-Authenticate")).startsWith("Basic");
			assertThat(response.getHeader("Cache-Control")).contains("no-store");
		}
		assertThat(userExists(sub)).isTrue();
	}

	@Test
	void aHintThatIsNotValidForTheClientIs400AndNothingIsDeleted() throws Exception {
		String sub = login(8005).getName();
		JWKSource<SecurityContext> foreign = new ImmutableJWKSet<>(new JWKSet(new RSAKeyGenerator(2048).keyID("foreign").generate()));
		String real = validHint(sub);
		List<String> bad = List.of(hint(this.jwkSource, ISSUER, "consent-app", sub, null), // aud of another client
				hint(foreign, ISSUER, "app", sub, null), hint(this.jwkSource, "http://evil.example", "app", sub, null),
				hint(this.jwkSource, ISSUER, "app", sub, "openid api"), // access token
				hint(this.jwkSource, ISSUER, "app", "not-a-uuid", null), real.substring(0, real.lastIndexOf('.') + 1),
				"garbage", "");

		for (String hint : bad) {
			MockHttpServletResponse response = erase(hint);
			assertThat(response.getStatus()).as(hint).isEqualTo(400);
			assertThat(userExists(sub)).as(hint).isTrue();
		}
		assertThat(erase((String) null).getStatus()).isEqualTo(400);
		// the hint must not travel in the URL
		var inUrl = this.mvc.perform(post("/account/erase").queryParam("id_token_hint", real)
			.contentType(MediaType.APPLICATION_FORM_URLENCODED)
			.header("Authorization", basic("app", "app-secret"))).andReturn().getResponse();
		assertThat(inUrl.getStatus()).isEqualTo(400);
		assertThat(userExists(sub)).isTrue();
	}

	@Test
	void twoAudiencesAreRefused() throws Exception {
		String sub = login(8006).getName();
		JwtClaimsSet two = JwtClaimsSet.builder()
			.issuer(ISSUER)
			.subject(sub)
			.audience(List.of("app", "consent-app"))
			.issuedAt(Instant.now())
			.expiresAt(Instant.now().plusSeconds(60))
			.build();
		String token = new NimbusJwtEncoder(this.jwkSource)
			.encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).build(), two))
			.getTokenValue();

		assertThat(erase(token).getStatus()).isEqualTo(400);
		assertThat(userExists(sub)).isTrue();
	}

	@Test
	void anotherClientCanEraseWithItsOwnHintButNotWithSomeoneElses() throws Exception {
		String sub = login(8007).getName();
		String consentHint = hint(this.jwkSource, ISSUER, "consent-app", sub, null);

		assertThat(erase(basic("app", "app-secret"), consentHint).getStatus()).isEqualTo(400);
		assertThat(userExists(sub)).isTrue();
		assertThat(erase(basic("consent-app", "consent-secret"), consentHint).getStatus()).isEqualTo(200);
		assertThat(userExists(sub)).isFalse();
	}

	@Test
	void theRemovedBrowserPathErasesNothing() throws Exception {
		OAuth2AuthenticationToken login = login(8012);
		MockHttpSession session = sessionOf(login);

		MockHttpServletResponse anonymous = this.mvc.perform(get("/account/delete")).andReturn().getResponse();
		MockHttpServletResponse get = this.mvc.perform(get("/account/delete").session(session)).andReturn().getResponse();
		MockHttpServletResponse post = this.mvc.perform(post("/account/delete").session(session).with(csrf())).andReturn().getResponse();

		assertThat(anonymous.getStatus()).isEqualTo(302);
		assertThat(get.getStatus()).isEqualTo(404);
		assertThat(post.getStatus()).isEqualTo(404);
		assertThat(userExists(login.getName())).isTrue();
	}

	@Test
	void aSessionOfAnErasedUserIsDroppedAndLoginStartsAgain() throws Exception {
		OAuth2AuthenticationToken login = login(8010);
		MockHttpSession session = sessionOf(login);
		assertThat(this.mvc.perform(get("/some/page").session(session)).andReturn().getResponse().getStatus()).isNotEqualTo(302);
		erase(validHint(login.getName()));

		// login chain
		MockHttpServletResponse stale = this.mvc.perform(get("/some/page").session(session)).andReturn().getResponse();
		assertThat(stale.getStatus()).isEqualTo(302);
		assertThat(stale.getRedirectedUrl()).endsWith("/oauth2/authorization/github");
		assertThat(session.isInvalid()).isTrue();

		// authorization endpoint: no code for the deleted sub, the login starts again; no user is recreated
		MockHttpSession again = sessionOf(login);
		long users = count("users", "1", 1);
		MockHttpServletResponse authorize = this.mvc
			.perform(get("/oauth2/authorize").session(again)
				.queryParam("response_type", "code")
				.queryParam("client_id", "app")
				.queryParam("scope", "openid")
				.queryParam("redirect_uri", "http://localhost:8081/login/oauth2/code/idp")
				.queryParam("code_challenge", "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM")
				.queryParam("code_challenge_method", "S256")
				.accept(MediaType.TEXT_HTML))
			.andReturn()
			.getResponse();
		assertThat(authorize.getStatus()).isEqualTo(302);
		assertThat(authorize.getRedirectedUrl()).endsWith("/oauth2/authorization/github");
		assertThat(again.isInvalid()).isTrue();
		assertThat(count("users", "1", 1)).isEqualTo(users);
		assertThat(count("oauth2_authorization", "principal_name", login.getName())).isZero();
	}

	@Test
	void aLiveSessionIsNotTouchedByTheGuard() throws Exception {
		OAuth2AuthenticationToken login = login(8011);
		MockHttpSession session = sessionOf(login);

		assertThat(this.mvc.perform(get("/some/page").session(session)).andReturn().getResponse().getStatus()).isNotEqualTo(302);
		assertThat(session.isInvalid()).isFalse();
	}

}
