package com.javanix.idp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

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
import org.springframework.test.web.servlet.MockMvc;

/** With {@code idp.account-deleted-url} unset the erase call answers {@code {"redirect":null}}. */
@SpringBootTest(properties = "idp.account-deleted-url=")
@AutoConfigureMockMvc
class AccountEraseNoUrlTest extends PostgresTestBase {

	@Autowired
	MockMvc mvc;

	@Autowired
	InternalUserService userService;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	JWKSource<SecurityContext> jwkSource;

	private OAuth2User user(int githubId) {
		Map<String, Object> attributes = Map.of("id", githubId, "login", "erase-" + githubId);
		return this.userService.map("github",
				new DefaultOAuth2User(List.of(new OAuth2UserAuthority(attributes)), attributes, "login"));
	}

	private boolean exists(String sub) {
		return this.jdbc.sql("select count(*) from users where id = ?").param(UUID.fromString(sub)).query(Long.class).single() == 1;
	}

	@Test
	void redirectIsNullWhenNothingIsConfigured() throws Exception {
		String sub = user(8101).getName();
		JwtClaimsSet claims = JwtClaimsSet.builder()
			.issuer("http://localhost:9000")
			.subject(sub)
			.audience(List.of("app"))
			.issuedAt(Instant.now())
			.expiresAt(Instant.now().plusSeconds(60))
			.build();
		String hint = new NimbusJwtEncoder(this.jwkSource)
			.encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).build(), claims))
			.getTokenValue();

		MockHttpServletResponse response = this.mvc
			.perform(post("/account/erase").contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.param("id_token_hint", hint)
				.header("Authorization",
						"Basic " + Base64.getEncoder().encodeToString("app:app-secret".getBytes(StandardCharsets.UTF_8))))
			.andReturn()
			.getResponse();

		assertThat(response.getStatus()).isEqualTo(200);
		assertThat(response.getContentAsString()).isEqualTo("{\"redirect\":null}");
		assertThat(exists(sub)).isFalse();
	}

}
