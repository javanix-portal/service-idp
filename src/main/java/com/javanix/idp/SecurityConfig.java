package com.javanix.idp;

import java.util.ArrayList;
import java.util.List;

import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.security.oauth2.server.authorization.autoconfigure.servlet.OAuth2AuthorizationServerProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.oidc.OidcScopes;
import org.springframework.security.oauth2.core.oidc.StandardClaimNames;
import org.springframework.security.oauth2.core.oidc.endpoint.OidcParameterNames;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.authorization.JdbcOAuth2AuthorizationConsentService;
import org.springframework.security.oauth2.server.authorization.JdbcOAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.client.InMemoryRegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import org.springframework.security.oauth2.server.authorization.token.JwtEncodingContext;
import org.springframework.security.oauth2.server.authorization.token.OAuth2TokenCustomizer;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.authentication.logout.LogoutFilter;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.util.matcher.MediaTypeRequestMatcher;

@Configuration
@EnableConfigurationProperties({ OAuth2AuthorizationServerProperties.class, BackchannelLogoutProperties.class })
class SecurityConfig {

	/**
	 * The actuator lives on its own management port (never published, only the monitoring namespace reaches it) but
	 * the parent context's filter chains apply there too: without this one Prometheus is redirected to the GitHub login.
	 * Only the {@code prometheus} endpoint is exposed (application.yml). On the app port nothing serves /actuator, so
	 * permitting it there yields a 404, not data. CSRF protection stays on (default): Prometheus only sends GET, which it
	 * never blocks, and nothing here is state-changing or session-based.
	 */
	@Bean
	@Order(0)
	SecurityFilterChain managementChain(HttpSecurity http) {
		http.securityMatcher("/actuator/**");
		http.authorizeHttpRequests((a) -> a.anyRequest().permitAll());
		return http.build();
	}

	/** Signature and key only: expiry is accepted for a hint, the issuer and audience are compared by the callers. */
	private static NimbusJwtDecoder hintDecoder(JWKSource<SecurityContext> jwkSource) {
		NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSource(jwkSource).build();
		decoder.setJwtValidator((jwt) -> OAuth2TokenValidatorResult.success());
		return decoder;
	}

	/**
	 * {@code POST /account/erase}, the app backends' server-to-server erase call. Its own chain: no login session and no
	 * CSRF token (the client's HTTP Basic credentials, checked by the filter, are the proof; a cross-site browser cannot
	 * send them), stateless. Only this one method and path are loosened; everything else stays in the other chains.
	 */
	@Bean
	@Order(-1)
	SecurityFilterChain accountEraseChain(HttpSecurity http, JWKSource<SecurityContext> jwkSource,
			AuthorizationServerSettings settings, RegisteredClientRepository clients, AccountDeletion deletion,
			@Value("${idp.account-deleted-url:}") String accountDeletedUrl) {
		http.securityMatcher(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/account/erase"));
		http.csrf((csrf) -> csrf.disable());
		http.sessionManagement((s) -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS));
		http.authorizeHttpRequests((a) -> a.anyRequest().permitAll());
		http.addFilterBefore(new AccountEraseFilter(new IdTokenHint(hintDecoder(jwkSource), settings.getIssuer()), clients,
				deletion, accountDeletedUrl), AuthorizationFilter.class);
		return http.build();
	}

	/** Authorization server endpoints (/oauth2/*, /.well-known/*, jwks). Unauthenticated browsers go to GitHub. */
	@Bean
	@Order(1)
	SecurityFilterChain authorizationServerChain(HttpSecurity http, JWKSource<SecurityContext> jwkSource,
			AuthorizationServerSettings settings, RegisteredClientRepository clients, JdbcClient jdbc,
			BackchannelLogout backchannelLogout) {
		NimbusJwtDecoder hintDecoder = hintDecoder(jwkSource);
		// a session of an erased user must not authorize anything: login again
		http.addFilterAfter(new StaleSessionGuard(jdbc), SecurityContextHolderFilter.class);
		// where the library registers its own logout endpoint, added first so that endpoint is never reached
		http.addFilterBefore(new RpLogoutFilter(settings.getOidcLogoutEndpoint(), hintDecoder, settings.getIssuer(), clients, jdbc,
					backchannelLogout),
				LogoutFilter.class);
		http.oauth2AuthorizationServer((as) -> {
			http.securityMatcher(as.getEndpointsMatcher());
			as.oidc(Customizer.withDefaults());
		});
		http.authorizeHttpRequests((a) -> a.anyRequest().authenticated());
		http.exceptionHandling((e) -> e.defaultAuthenticationEntryPointFor(
				new LoginUrlAuthenticationEntryPoint("/oauth2/authorization/github"),
				new MediaTypeRequestMatcher(MediaType.TEXT_HTML)));
		return http.build();
	}

	/** Everything else: login through GitHub (the only upstream), mapped to an internal user. */
	@Bean
	@Order(2)
	SecurityFilterChain loginChain(HttpSecurity http, InternalUserService userService, JdbcClient jdbc) {
		// a session of an erased user is dropped here, so the login starts again
		http.addFilterAfter(new StaleSessionGuard(jdbc), SecurityContextHolderFilter.class);
		http.authorizeHttpRequests((a) -> a.requestMatchers("/error").permitAll().anyRequest().authenticated());
		http.oauth2Login((login) -> login.userInfoEndpoint((info) -> info.userService(userService)));
		return http.build();
	}

	/**
	 * Clients and issuer come from Boot's own schema, spring.security.oauth2.authorizationserver.*. Boot's auto-configuration
	 * would register them too, but decides that when AOT processing runs (a property condition), before any client is
	 * configured, so in the AOT image its beans would be missing. Declaring the beans here makes that independent of the
	 * build. The client's key in the properties is its internal id: authorizations and consents point at it.
	 */
	@Bean
	RegisteredClientRepository registeredClientRepository(OAuth2AuthorizationServerProperties properties,
			BackchannelLogoutProperties backchannel, @Value("${idp.allow-noop-secrets:false}") boolean allowNoopSecrets) {
		List<RegisteredClient> clients = new ArrayList<>();
		properties.getClient().forEach((key, client) -> {
			OAuth2AuthorizationServerProperties.Registration registration = client.getRegistration();
			if (!allowNoopSecrets) {
				requireEncodedSecret(key, registration.getClientSecret());
			}
			RegisteredClient.Builder builder = RegisteredClient.withId(key)
				.clientId(registration.getClientId())
				.clientSecret(registration.getClientSecret())
				.clientName((registration.getClientName() != null) ? registration.getClientName() : registration.getClientId());
			registration.getClientAuthenticationMethods()
				.forEach((method) -> builder.clientAuthenticationMethod(new ClientAuthenticationMethod(method)));
			registration.getAuthorizationGrantTypes().forEach((grant) -> builder.authorizationGrantType(new AuthorizationGrantType(grant)));
			registration.getRedirectUris().forEach(builder::redirectUri);
			registration.getPostLogoutRedirectUris().forEach(builder::postLogoutRedirectUri);
			registration.getScopes().forEach(builder::scope);
			ClientSettings.Builder settings = ClientSettings.builder()
				.requireProofKey(client.isRequireProofKey())
				.requireAuthorizationConsent(client.isRequireAuthorizationConsent());
			String logoutUri = backchannel.backchannelLogoutUris().get(key);
			if (logoutUri != null && !logoutUri.isBlank()) {
				settings.setting(BackchannelLogout.URI_SETTING, BackchannelLogout.validated(key, logoutUri).toString());
			}
			builder.clientSettings(settings.build());
			OAuth2AuthorizationServerProperties.Token token = client.getToken();
			builder.tokenSettings(TokenSettings.builder()
				.reuseRefreshTokens(token.isReuseRefreshTokens())
				.accessTokenTimeToLive(token.getAccessTokenTimeToLive())
				.refreshTokenTimeToLive(token.getRefreshTokenTimeToLive())
				.build());
			clients.add(builder.build());
		});
		return new InMemoryRegisteredClientRepository(clients);
	}

	/**
	 * Client secrets must carry a real password-encoder prefix; {noop} or a bare value would store the secret in clear.
	 * Local development opts out with idp.allow-noop-secrets=true.
	 */
	static void requireEncodedSecret(String clientKey, String secret) {
		if (secret != null && !secret.matches("^\\{(bcrypt|pbkdf2|scrypt|argon2)\\}.+")) {
			throw new IllegalStateException("client '" + clientKey + "': the secret must be encoded ({bcrypt}...); "
					+ "set idp.allow-noop-secrets=true only for local development");
		}
	}

	/** Sends the back-channel logout notifications; the clients to tell are the keys of {@code idp.backchannel-logout-uris}. */
	@Bean
	BackchannelLogout backchannelLogout(RegisteredClientRepository clients, BackchannelLogoutProperties properties,
			JWKSource<SecurityContext> jwkSource) {
		return new BackchannelLogout(clients, properties.backchannelLogoutUris(), jwkSource);
	}

	@Bean
	AuthorizationServerSettings authorizationServerSettings(OAuth2AuthorizationServerProperties properties) {
		AuthorizationServerSettings.Builder settings = AuthorizationServerSettings.builder();
		if (properties.getIssuer() != null && !properties.getIssuer().isBlank()) {
			settings.issuer(properties.getIssuer());
		}
		return settings.build();
	}

	// The signing key is generated by Boot at every start (TODO.md: a stable key from a Secret). The two services
	// below must be declared with their concrete types: Spring Authorization Server's AOT processor matches on the
	// bean class, and without it the native image misses the Jackson hints.
	@Bean
	JdbcOAuth2AuthorizationService authorizationService(JdbcTemplate jdbc, RegisteredClientRepository clients) {
		return new JdbcOAuth2AuthorizationService(jdbc, clients);
	}

	@Bean
	JdbcOAuth2AuthorizationConsentService authorizationConsentService(JdbcTemplate jdbc,
			RegisteredClientRepository clients) {
		return new JdbcOAuth2AuthorizationConsentService(jdbc, clients);
	}

	/**
	 * Claims added to issued JWTs. The immutable numeric GitHub id goes into every token ({@code github_id}, the claim the
	 * apps use to link accounts). With the {@code profile} scope the ID token also carries the standard profile claims the
	 * apps read (RWX requires {@code preferred_username}): the GitHub login, display name (login when unset) and avatar.
	 */
	@Bean
	OAuth2TokenCustomizer<JwtEncodingContext> githubClaims() {
		return (context) -> {
			if (!(context.getPrincipal() instanceof OAuth2AuthenticationToken token)
					|| !(token.getPrincipal() instanceof OAuth2User user)) {
				return;
			}
			Object githubId = user.getAttributes().get("id");
			if (githubId != null) {
				context.getClaims().claim("github_id", githubId);
			}
			if (OidcParameterNames.ID_TOKEN.equals(context.getTokenType().getValue())
					&& context.getAuthorizedScopes().contains(OidcScopes.PROFILE)
					&& user.getAttributes().get("login") instanceof String login && !login.isBlank()) {
				context.getClaims().claim(StandardClaimNames.PREFERRED_USERNAME, login);
				context.getClaims()
					.claim(StandardClaimNames.NAME,
							(user.getAttributes().get("name") instanceof String name && !name.isBlank()) ? name : login);
				if (user.getAttributes().get("avatar_url") instanceof String avatar && !avatar.isBlank()) {
					context.getClaims().claim(StandardClaimNames.PICTURE, avatar);
				}
			}
		};
	}

}
