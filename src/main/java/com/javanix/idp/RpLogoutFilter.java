package com.javanix.idp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.web.authentication.logout.CookieClearingLogoutHandler;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.web.util.UriUtils;

/**
 * RP-initiated logout (/connect/logout), replacing the library's endpoint, which resolves the hint through
 * {@code oauth2_authorization} rows (deleted after a day) and answers 400 otherwise.
 * <p>
 * The hint is trusted only when its signature verifies against this server's own keys, the issuer is this server and
 * {@code aud} is one registered client; expiry is deliberately ignored (the app keeps its session for 30 days). Then the
 * client comes from {@code aud}, and the user is redirected only to a post-logout URI registered for it (exact match).
 * Anything else ends the IdP session and shows the neutral signed-out page: no redirect, no error, no detail.
 */
class RpLogoutFilter extends OncePerRequestFilter {

	private static final String SIGNED_OUT = """
			<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">\
			<title>Signed out</title></head><body><p>You are signed out.</p></body></html>""";

	private final RequestMatcher matcher;

	private final NimbusJwtDecoder decoder;

	private final String configuredIssuer;

	private final RegisteredClientRepository clients;

	private final JdbcClient jdbc;

	private final BackchannelLogout backchannelLogout;

	private final SecurityContextLogoutHandler endSession = new SecurityContextLogoutHandler();

	private final CookieClearingLogoutHandler clearCookie = new CookieClearingLogoutHandler("JSESSIONID");

	RpLogoutFilter(String endpoint, NimbusJwtDecoder decoder, String configuredIssuer, RegisteredClientRepository clients,
			JdbcClient jdbc, BackchannelLogout backchannelLogout) {
		PathPatternRequestMatcher.Builder paths = PathPatternRequestMatcher.withDefaults();
		this.matcher = new OrRequestMatcher(paths.matcher(HttpMethod.GET, endpoint), paths.matcher(HttpMethod.POST, endpoint));
		this.decoder = decoder;
		this.configuredIssuer = configuredIssuer;
		this.clients = clients;
		this.jdbc = jdbc;
		this.backchannelLogout = backchannelLogout;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		if (!this.matcher.matches(request)) {
			chain.doFilter(request, response);
			return;
		}
		Jwt hint = verifiedHint(request);
		RegisteredClient client = (hint != null) ? this.clients.findByClientId(hint.getAudience().get(0)) : null;

		// the user: the IdP session's principal (its name is the internal id, the token sub), else the verified hint
		Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
		String sub = (authentication != null && authentication.isAuthenticated()
				&& !(authentication instanceof AnonymousAuthenticationToken)) ? authentication.getName() : null;
		if (sub == null && client != null) {
			// a hint is trusted as before only when it names a registered client
			sub = hint.getSubject();
		}

		// whatever the hint, the IdP login session ends, so the next authorization asks for a login again
		this.endSession.logout(request, response, authentication);
		this.clearCookie.logout(request, response, null);

		if (sub != null) {
			// single logout: the authorizations of this user for every client (refresh tokens, codes) go, and every
			// client with a back-channel logout URI is told, so the apps end their own sessions of that user too
			this.jdbc.sql("delete from oauth2_authorization where principal_name = ?").param(sub).update();
			this.backchannelLogout.notifyClients(sub, issuer(request));
		}

		if (client == null) {
			signedOut(response);
			return;
		}
		String requested = request.getParameter("post_logout_redirect_uri");
		// redirect to the registered value itself (picked from the client's list), never to the request's string
		String target = client.getPostLogoutRedirectUris().stream().filter((uri) -> uri.equals(requested)).findFirst().orElse(null);
		if (target == null) {
			signedOut(response);
			return;
		}
		UriComponentsBuilder redirect = UriComponentsBuilder.fromUriString(target);
		String state = request.getParameter("state");
		if (state != null) {
			redirect.queryParam("state", UriUtils.encode(state, StandardCharsets.UTF_8));
		}
		response.sendRedirect(redirect.build(true).toUriString());
	}

	/** The hint when it is a signed ID token of this server for exactly one audience, else null. Expiry is not checked. */
	private Jwt verifiedHint(HttpServletRequest request) {
		String token = request.getParameter("id_token_hint");
		if (token == null || token.isBlank()) {
			return null;
		}
		try {
			Jwt jwt = this.decoder.decode(token);
			List<String> audience = jwt.getAudience();
			// access tokens carry a scope claim; only an ID token counts as a hint
			boolean idToken = audience != null && audience.size() == 1 && jwt.getSubject() != null && !jwt.hasClaim("scope");
			return (idToken && issuerOk(jwt, request)) ? jwt : null;
		}
		catch (JwtException ex) {
			return null;
		}
	}

	private boolean issuerOk(Jwt jwt, HttpServletRequest request) {
		return issuer(request).equals(jwt.getIssuer() != null ? jwt.getIssuer().toString() : null);
	}

	/** The issuer of the tokens: the configured one, else derived from the request, as the library does. */
	private String issuer(HttpServletRequest request) {
		return (this.configuredIssuer != null) ? this.configuredIssuer
				: ServletUriComponentsBuilder.fromContextPath(request).build().toUriString();
	}

	private static void signedOut(HttpServletResponse response) throws IOException {
		response.setStatus(HttpServletResponse.SC_OK);
		response.setContentType(MediaType.TEXT_HTML_VALUE);
		response.setCharacterEncoding(StandardCharsets.UTF_8.name());
		response.getWriter().write(SIGNED_OUT);
	}

}
