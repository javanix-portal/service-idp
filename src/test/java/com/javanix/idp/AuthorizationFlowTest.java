package com.javanix.idp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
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
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.FactorGrantedAuthority;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.oauth2.core.user.OAuth2UserAuthority;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Drives the real endpoints with MockMvc. The GitHub hop is replaced by a principal built through the same
 * InternalUserService mapping the login chain uses, so the persistence, token and user-mapping code is the real one.
 */
@SpringBootTest
@AutoConfigureMockMvc
class AuthorizationFlowTest extends PostgresTestBase {

	private static final String APP_REDIRECT = "http://localhost:8081/login/oauth2/code/idp";

	@Autowired
	MockMvc mvc;

	@Autowired
	InternalUserService userService;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	RegisteredClientRepository clients;

	@Autowired
	JWKSource<SecurityContext> jwkSource;

	// ---- helpers ---------------------------------------------------------------------------------------------

	private OAuth2AuthenticationToken githubLogin(int githubId) {
		Map<String, Object> attributes = Map.of("id", githubId, "login", "octocat-" + githubId, "name", "The Octocat",
				"avatar_url", "https://avatars.example/" + githubId);
		DefaultOAuth2User external = new DefaultOAuth2User(List.of(new OAuth2UserAuthority(attributes)), attributes, "login");
		OAuth2User mapped = this.userService.map("github", external);
		// the real OAuth2LoginAuthenticationProvider adds this authority; the ID token's auth_time is derived from it
		List<GrantedAuthority> authorities = new ArrayList<>(mapped.getAuthorities());
		authorities.add(FactorGrantedAuthority.fromAuthority(FactorGrantedAuthority.AUTHORIZATION_CODE_AUTHORITY));
		return new OAuth2AuthenticationToken(mapped, authorities, "github");
	}

	private static String newVerifier() {
		byte[] bytes = new byte[48];
		new SecureRandom().nextBytes(bytes);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}

	private static String challenge(String verifier) throws Exception {
		byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
		return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
	}

	private MvcResult authorize(String clientId, String redirect, String scope, String verifier, OAuth2AuthenticationToken login)
			throws Exception {
		return this.mvc.perform(get("/oauth2/authorize").queryParam("response_type", "code")
			.queryParam("client_id", clientId)
			.queryParam("scope", scope)
			.queryParam("redirect_uri", redirect)
			.queryParam("state", "st-" + UUID.randomUUID())
			.queryParam("code_challenge", challenge(verifier))
			.queryParam("code_challenge_method", "S256")
			.with(authentication(login))).andReturn();
	}

	private String authorizationCode(String clientId, String redirect, String scope, String verifier,
			OAuth2AuthenticationToken login) throws Exception {
		MvcResult result = authorize(clientId, redirect, scope, verifier, login);
		assertThat(result.getResponse().getStatus()).as("authorize response").isEqualTo(302);
		String code = UriComponentsBuilder.fromUriString(result.getResponse().getRedirectedUrl())
			.build()
			.getQueryParams()
			.getFirst("code");
		assertThat(code).isNotBlank();
		return code;
	}

	private String exchangeCode(String code, String redirect, String verifier) throws Exception {
		return this.mvc.perform(post("/oauth2/token").with(httpBasic("app", "app-secret"))
			.param("grant_type", "authorization_code")
			.param("code", code)
			.param("redirect_uri", redirect)
			.param("code_verifier", verifier)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
	}

	private static String claims(String jwt) {
		return new String(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]), StandardCharsets.UTF_8);
	}

	private String loginAndGetTokens(OAuth2AuthenticationToken login) throws Exception {
		String verifier = newVerifier();
		return exchangeCode(authorizationCode("app", APP_REDIRECT, "openid profile", verifier, login), APP_REDIRECT, verifier);
	}

	// ---- tests -----------------------------------------------------------------------------------------------

	@Test
	void userinfoAcceptsTheAccessTokenItIssued() throws Exception {
		OAuth2AuthenticationToken login = githubLogin(1_000_020);
		String access = JsonPath.read(loginAndGetTokens(login), "$.access_token");

		this.mvc.perform(get("/userinfo").header("Authorization", "Bearer " + access))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.sub").value(login.getName()));
		// no token: API callers get 401 (browsers are sent to the GitHub login instead)
		this.mvc.perform(get("/userinfo").accept(MediaType.APPLICATION_JSON)).andExpect(status().isUnauthorized());
	}

	@Test
	void authorizationCodeFlowIssuesTheInternalSubAndTheGithubId() throws Exception {
		OAuth2AuthenticationToken login = githubLogin(1_000_001);
		String tokens = loginAndGetTokens(login);

		String access = claims(JsonPath.read(tokens, "$.access_token"));
		String id = claims(JsonPath.read(tokens, "$.id_token"));
		assertThat(JsonPath.<String>read(access, "$.sub")).isEqualTo(login.getName());
		assertThat(JsonPath.<String>read(id, "$.sub")).isEqualTo(login.getName());
		assertThat(UUID.fromString(login.getName())).isNotNull();
		assertThat(JsonPath.<Integer>read(access, "$.github_id")).isEqualTo(1_000_001);
		assertThat(JsonPath.<Integer>read(id, "$.github_id")).isEqualTo(1_000_001);
		assertThat(JsonPath.<String>read(id, "$.aud")).isEqualTo("app");
		// profile claims the apps read (RWX requires preferred_username); only the ID token carries them
		assertThat(JsonPath.<String>read(id, "$.preferred_username")).isEqualTo("octocat-1000001");
		assertThat(JsonPath.<String>read(id, "$.name")).isEqualTo("The Octocat");
		assertThat(JsonPath.<String>read(id, "$.picture")).isEqualTo("https://avatars.example/1000001");
		assertThat(access).doesNotContain("preferred_username");
		assertThat(JsonPath.<String>read(tokens, "$.refresh_token")).isNotBlank();
	}

	@Test
	void theSameUpstreamAccountKeepsTheSubAcrossLogins() throws Exception {
		OAuth2AuthenticationToken first = githubLogin(1_000_002);
		OAuth2AuthenticationToken second = githubLogin(1_000_002);
		assertThat(second.getName()).isEqualTo(first.getName());
		String sub = JsonPath.read(claims(JsonPath.read(loginAndGetTokens(second), "$.access_token")), "$.sub");
		assertThat(sub).isEqualTo(first.getName());
		assertThat(this.jdbc.sql("select count(*) from credentials where type = 'github' and external_id = '1000002'")
			.query(Long.class)
			.single()).isEqualTo(1L);
		assertThat(githubLogin(1_000_003).getName()).isNotEqualTo(first.getName());
	}

	@Test
	void refreshTokensRotateAndTheOldOneStopsWorking() throws Exception {
		OAuth2AuthenticationToken login = githubLogin(1_000_004);
		String tokens = loginAndGetTokens(login);
		String oldRefresh = JsonPath.read(tokens, "$.refresh_token");

		String refreshed = this.mvc.perform(post("/oauth2/token").with(httpBasic("app", "app-secret"))
			.param("grant_type", "refresh_token")
			.param("refresh_token", oldRefresh)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		assertThat(JsonPath.<String>read(claims(JsonPath.read(refreshed, "$.access_token")), "$.sub")).isEqualTo(login.getName());
		assertThat(JsonPath.<String>read(refreshed, "$.refresh_token")).isNotEqualTo(oldRefresh);

		this.mvc.perform(post("/oauth2/token").with(httpBasic("app", "app-secret"))
			.param("grant_type", "refresh_token")
			.param("refresh_token", oldRefresh)).andExpect(status().isBadRequest());
	}

	@Test
	void publicClientsWorkWithPkceAndGetNoRefreshToken() throws Exception {
		OAuth2AuthenticationToken login = githubLogin(1_000_005);
		String verifier = newVerifier();
		String code = authorizationCode("public-spa", "http://localhost:5173/callback", "openid", verifier, login);
		String tokens = this.mvc.perform(post("/oauth2/token").param("grant_type", "authorization_code")
			.param("client_id", "public-spa")
			.param("code", code)
			.param("redirect_uri", "http://localhost:5173/callback")
			.param("code_verifier", verifier)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		assertThat(JsonPath.<String>read(claims(JsonPath.read(tokens, "$.access_token")), "$.sub")).isEqualTo(login.getName());
		assertThat(tokens).doesNotContain("refresh_token");
	}

	@Test
	void pkceIsRequiredForAuthorizationCode() throws Exception {
		MvcResult result = this.mvc.perform(get("/oauth2/authorize").queryParam("response_type", "code")
			.queryParam("client_id", "app")
			.queryParam("scope", "openid")
			.queryParam("redirect_uri", APP_REDIRECT)
			.queryParam("state", "x")
			.with(authentication(githubLogin(1_000_006)))).andReturn();
		assertThat(result.getResponse().getRedirectedUrl()).contains("error=invalid_request");
	}

	@Test
	void wrongCodeVerifierIsRejected() throws Exception {
		String verifier = newVerifier();
		String code = authorizationCode("app", APP_REDIRECT, "openid", verifier, githubLogin(1_000_007));
		this.mvc.perform(post("/oauth2/token").with(httpBasic("app", "app-secret"))
			.param("grant_type", "authorization_code")
			.param("code", code)
			.param("redirect_uri", APP_REDIRECT)
			.param("code_verifier", newVerifier())).andExpect(status().isBadRequest());
	}

	@Test
	void consentIsAskedOnceAndThenRemembered() throws Exception {
		OAuth2AuthenticationToken login = githubLogin(1_000_008);
		String verifier = newVerifier();
		MvcResult consentPage = authorize("consent-app", "http://localhost:8082/cb", "openid profile", verifier, login);
		assertThat(consentPage.getResponse().getStatus()).isEqualTo(200);
		Matcher state = Pattern.compile("name=\"state\" value=\"([^\"]+)\"").matcher(consentPage.getResponse().getContentAsString());
		assertThat(state.find()).as("consent page carries the state").isTrue();

		MvcResult approved = this.mvc.perform(post("/oauth2/authorize").param("client_id", "consent-app")
			.param("state", state.group(1))
			.param("scope", "profile")
			.with(authentication(login))).andReturn();
		assertThat(approved.getResponse().getStatus()).isEqualTo(302);
		assertThat(approved.getResponse().getRedirectedUrl()).startsWith("http://localhost:8082/cb").contains("code=");
		assertThat(this.jdbc.sql("""
				select count(*) from oauth2_authorization_consent
				where principal_name = ? and registered_client_id = ?""")
			.param(login.getName())
			.param(this.clients.findByClientId("consent-app").getId())
			.query(Long.class)
			.single()).isEqualTo(1L);

		MvcResult again = authorize("consent-app", "http://localhost:8082/cb", "openid profile", newVerifier(), login);
		assertThat(again.getResponse().getStatus()).as("no second consent screen").isEqualTo(302);
		assertThat(again.getResponse().getRedirectedUrl()).contains("code=");
	}

	@Test
	void rpInitiatedLogoutRedirectsToARegisteredUriAndRejectsOthers() throws Exception {
		OAuth2AuthenticationToken login = githubLogin(1_000_010);
		String idToken = JsonPath.read(loginAndGetTokens(login), "$.id_token");

		MvcResult ok = this.mvc.perform(get("/connect/logout").queryParam("id_token_hint", idToken)
			.queryParam("post_logout_redirect_uri", "http://localhost:8081/")
			.queryParam("state", "bye")
			.with(authentication(login))).andReturn();
		assertThat(ok.getResponse().getStatus()).isEqualTo(302);
		assertThat(ok.getResponse().getRedirectedUrl()).isEqualTo("http://localhost:8081/?state=bye");

		MvcResult bad = this.mvc.perform(get("/connect/logout").queryParam("id_token_hint", idToken)
			.queryParam("post_logout_redirect_uri", "http://evil.example/")
			.with(authentication(login))).andReturn();
		assertThat(bad.getResponse().getRedirectedUrl() == null || !bad.getResponse().getRedirectedUrl().startsWith("http://evil.example"))
			.as("unregistered post-logout redirect must not be followed")
			.isTrue();
	}

	// ---- RP-initiated logout ---------------------------------------------------------------------------------

	private static final String APP_HOME = "http://localhost:8081/";

	/** An ID-token-shaped JWT signed with the given keys; the server's own keys make it validly signed. */
	private String hint(JWKSource<SecurityContext> keys, String issuer, String aud, String sub, Instant expires) {
		JwtClaimsSet claims = JwtClaimsSet.builder()
			.issuer(issuer)
			.subject(sub)
			.audience(List.of(aud))
			.issuedAt(expires.minusSeconds(300))
			.expiresAt(expires)
			.build();
		return new NimbusJwtEncoder(keys).encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).build(), claims))
			.getTokenValue();
	}

	private long rows(String principal) {
		return this.jdbc.sql("select count(*) from oauth2_authorization where principal_name = ?")
			.param(principal)
			.query(Long.class)
			.single();
	}

	private static MockHttpSession sessionOf(OAuth2AuthenticationToken login) {
		MockHttpSession session = new MockHttpSession();
		session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, new SecurityContextImpl(login));
		return session;
	}

	private MvcResult logout(String hint, String redirect, MockHttpSession session) throws Exception {
		var request = get("/connect/logout").queryParam("state", "bye");
		if (hint != null) {
			request.queryParam("id_token_hint", hint);
		}
		if (redirect != null) {
			request.queryParam("post_logout_redirect_uri", redirect);
		}
		return this.mvc.perform(request.session(session)).andReturn();
	}

	private static void assertSignedOutPage(MvcResult result) throws Exception {
		assertThat(result.getResponse().getStatus()).isEqualTo(200);
		assertThat(result.getResponse().getRedirectedUrl()).isNull();
		assertThat(result.getResponse().getContentAsString()).contains("You are signed out");
	}

	@Test
	void expiredButSignedHintWithoutItsAuthorizationRowStillReturnsToTheAppAndEndsTheIdpSession() throws Exception {
		OAuth2AuthenticationToken login = githubLogin(1_000_030);
		loginAndGetTokens(login);
		this.jdbc.sql("delete from oauth2_authorization where principal_name = ?").param(login.getName()).update();
		String expired = hint(this.jwkSource, "http://localhost:9000", "app", login.getName(), Instant.now().minusSeconds(3 * 86400));
		MockHttpSession session = sessionOf(login);

		MvcResult result = logout(expired, APP_HOME, session);

		assertThat(result.getResponse().getStatus()).isEqualTo(302);
		assertThat(result.getResponse().getRedirectedUrl()).isEqualTo(APP_HOME + "?state=bye");
		assertThat(session.isInvalid()).isTrue();
		assertThat(result.getResponse().getHeader("Set-Cookie")).startsWith("JSESSIONID=").contains("Max-Age=0");
	}

	@Test
	void freshHintRedirectsEndsTheSessionAndRemovesTheAuthorizationsOfThatUserAndClient() throws Exception {
		OAuth2AuthenticationToken login = githubLogin(1_000_031);
		OAuth2AuthenticationToken other = githubLogin(1_000_032);
		String idToken = JsonPath.read(loginAndGetTokens(login), "$.id_token");
		loginAndGetTokens(other);
		MockHttpSession session = sessionOf(login);
		assertThat(rows(login.getName())).isPositive();

		MvcResult result = logout(idToken, APP_HOME, session);

		assertThat(result.getResponse().getRedirectedUrl()).isEqualTo(APP_HOME + "?state=bye");
		assertThat(session.isInvalid()).isTrue();
		assertThat(rows(login.getName())).isZero();
		assertThat(rows(other.getName())).as("another user's authorizations stay").isPositive();
	}

	@Test
	void afterLogoutANewAuthorizationRequestAsksForLoginAgain() throws Exception {
		OAuth2AuthenticationToken login = githubLogin(1_000_033);
		MockHttpSession session = sessionOf(login);
		String verifier = newVerifier();
		var authorize = get("/oauth2/authorize").accept(MediaType.TEXT_HTML)
			.queryParam("response_type", "code")
			.queryParam("client_id", "app")
			.queryParam("scope", "openid")
			.queryParam("redirect_uri", APP_REDIRECT)
			.queryParam("code_challenge", challenge(verifier))
			.queryParam("code_challenge_method", "S256");
		assertThat(this.mvc.perform(authorize.session(session)).andReturn().getResponse().getRedirectedUrl()).contains("code=");

		String idToken = JsonPath.read(loginAndGetTokens(login), "$.id_token");
		logout(idToken, APP_HOME, session);

		// the browser has no session any more (the cookie is cleared): a new request goes to the upstream login
		MvcResult after = this.mvc.perform(authorize).andReturn();
		assertThat(after.getResponse().getRedirectedUrl()).endsWith("/oauth2/authorization/github");
	}

	@Test
	void hintsThatAreNotValidlySignedByThisServerForARegisteredClientNeverRedirect() throws Exception {
		OAuth2AuthenticationToken login = githubLogin(1_000_034);
		String real = JsonPath.read(loginAndGetTokens(login), "$.id_token");
		String sub = login.getName();
		Instant later = Instant.now().plusSeconds(600);
		JWKSource<SecurityContext> foreignKey = new ImmutableJWKSet<>(
				new JWKSet(new RSAKeyGenerator(2048).keyID("foreign").generate()));
		String otherSignature = real.substring(0, real.lastIndexOf('.') + 1)
				+ hint(foreignKey, "http://localhost:9000", "app", sub, later).split("\\.")[2];
		String accessToken = JsonPath.read(loginAndGetTokens(login), "$.access_token");
		List<String> bad = List.of(otherSignature, hint(foreignKey, "http://localhost:9000", "app", sub, later),
				hint(this.jwkSource, "http://evil.example", "app", sub, later),
				hint(this.jwkSource, "http://localhost:9000", "unknown-client", sub, later),
				real.substring(0, real.lastIndexOf('.') + 1), "garbage", accessToken, "");

		// loginAndGetTokens leaves its principal in the thread's test security context, which MockMvc applies to every
		// later request: clear it, the requests below have no login at all
		org.springframework.security.test.context.TestSecurityContextHolder.clearContext();
		for (String hint : bad) {
			// no IdP login session here: with one, the logout is the user's own and removes their authorizations (single
			// logout); the hint alone must never be enough when it is not valid
			MockHttpSession session = new MockHttpSession();
			MvcResult result = logout(hint, APP_HOME, session);
			assertSignedOutPage(result);
			assertThat(session.isInvalid()).as("session ended for hint %s", hint).isTrue();
		}
		assertThat(rows(sub)).as("an invalid hint removes no authorization").isPositive();
	}

	@Test
	void logoutWithoutAHintShowsTheSignedOutPageAndEndsTheSession() throws Exception {
		MockHttpSession session = sessionOf(githubLogin(1_000_035));
		assertSignedOutPage(logout(null, APP_HOME, session));
		assertThat(session.isInvalid()).isTrue();
		assertSignedOutPage(logout(null, null, new MockHttpSession()));
	}

	@Test
	void anUnregisteredOrMissingPostLogoutUriIsNotFollowedEvenWithAValidHint() throws Exception {
		OAuth2AuthenticationToken login = githubLogin(1_000_036);
		Instant later = Instant.now().plusSeconds(600);
		String valid = hint(this.jwkSource, "http://localhost:9000", "app", login.getName(), later);
		for (String uri : new String[] { "http://evil.example/", "http://localhost:8081/other", "http://localhost:8081", null }) {
			MockHttpSession session = sessionOf(login);
			assertSignedOutPage(logout(valid, uri, session));
			assertThat(session.isInvalid()).isTrue();
		}
	}

	@Test
	void clientCredentialsIssueATokenForTheClient() throws Exception {
		String body = this.mvc.perform(post("/oauth2/token").with(httpBasic("machine", "machine-secret"))
			.param("grant_type", "client_credentials")
			.param("scope", "api")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		String claims = claims(JsonPath.read(body, "$.access_token"));
		assertThat(JsonPath.<String>read(claims, "$.sub")).isEqualTo("machine");
		assertThat(JsonPath.<String>read(claims, "$.scope[0]")).isEqualTo("api");
		assertThat(body).doesNotContain("refresh_token");
	}

	@Test
	void badClientSecretIsRejected() throws Exception {
		this.mvc.perform(post("/oauth2/token").with(httpBasic("machine", "nope"))
			.param("grant_type", "client_credentials")
			.param("scope", "api")).andExpect(status().isUnauthorized());
	}

	@Test
	void browsersWithoutASessionAreSentToGithub() throws Exception {
		MvcResult result = this.mvc.perform(get("/oauth2/authorize").accept(MediaType.TEXT_HTML)
			.queryParam("response_type", "code")
			.queryParam("client_id", "app")
			.queryParam("scope", "openid")
			.queryParam("redirect_uri", APP_REDIRECT)
			.queryParam("code_challenge", "x")
			.queryParam("code_challenge_method", "S256")).andReturn();
		assertThat(result.getResponse().getStatus()).isEqualTo(302);
		assertThat(result.getResponse().getRedirectedUrl()).endsWith("/oauth2/authorization/github");
	}

	@Test
	void discoveryAndJwksAreServedAndUseTheConfiguredIssuer() throws Exception {
		String discovery = this.mvc.perform(get("/.well-known/openid-configuration")).andExpect(status().isOk()).andReturn()
			.getResponse()
			.getContentAsString();
		assertThat(JsonPath.<String>read(discovery, "$.issuer")).isEqualTo("http://localhost:9000");
		assertThat(JsonPath.<String>read(discovery, "$.jwks_uri")).isEqualTo("http://localhost:9000/oauth2/jwks");
		String jwks = this.mvc.perform(get("/oauth2/jwks")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		assertThat(JsonPath.<String>read(jwks, "$.keys[0].kty")).isEqualTo("RSA");
		assertThat(jwks).doesNotContain("\"d\"");
	}

	@Test
	void disabledUsersCannotLogIn() {
		githubLogin(1_000_009);
		this.jdbc.sql("""
				update users set disabled_at = now()
				where id = (select user_id from credentials where type = 'github' and external_id = '1000009')""").update();
		assertThatThrownBy(() -> githubLogin(1_000_009)).isInstanceOf(OAuth2AuthenticationException.class)
			.extracting((ex) -> ((OAuth2AuthenticationException) ex).getError().getErrorCode())
			.isEqualTo("access_denied");
	}

	@Test
	void upstreamLoginWithoutAStableIdIsRejected() {
		DefaultOAuth2User external = new DefaultOAuth2User(List.of(new OAuth2UserAuthority(Map.of("login", "x"))),
				Map.of("login", "x"), "login");
		assertThatThrownBy(() -> this.userService.map("github", external)).isInstanceOf(OAuth2AuthenticationException.class);
	}

}
