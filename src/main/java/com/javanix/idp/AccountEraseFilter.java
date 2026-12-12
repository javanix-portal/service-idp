package com.javanix.idp;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * {@code POST /account/erase}: the server-to-server erase call of an app's backend (a confidential client) after its
 * user confirmed in the app's own dialog. Runs alone in its own filter chain (no session, no CSRF: the HTTP Basic
 * credentials of the client are the proof, which a cross-site browser cannot send).
 * <p>
 * 1. client_secret_basic, verified against the registered clients like the token endpoint does: 401 with
 * {@code WWW-Authenticate: Basic} when missing or wrong. 2. {@code id_token_hint} in the form body ({@link IdTokenHint}:
 * our signature and issuer, an ID token, expiry ignored) whose single {@code aud} is the authenticated client: 400
 * otherwise. Then the {@code sub} is erased ({@link AccountDeletion}) and the answer is 200 JSON
 * {@code {"redirect": <idp.account-deleted-url or null>}}. Idempotent: an already erased user gets the same answer.
 * Neither the token nor the secret is logged.
 */
class AccountEraseFilter extends OncePerRequestFilter {

	private static final JsonMapper JSON = JsonMapper.builder().build();

	private final IdTokenHint hints;

	private final RegisteredClientRepository clients;

	private final AccountDeletion deletion;

	private final String redirect;

	private final PasswordEncoder encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();

	// compared against when the client is unknown, so that an unknown client costs as much as a wrong secret
	private final String dummyHash = this.encoder.encode("not-a-secret");

	AccountEraseFilter(IdTokenHint hints, RegisteredClientRepository clients, AccountDeletion deletion,
			String redirect) {
		this.hints = hints;
		this.clients = clients;
		this.deletion = deletion;
		this.redirect = checked(redirect);
	}

	/** The configured {@code idp.account-deleted-url}: null when unset, else an http(s) URL with a host; startup fails otherwise. */
	private static String checked(String configured) {
		if (configured == null || configured.isBlank()) {
			return null;
		}
		try {
			URI uri = URI.create(configured.trim());
			if (uri.getHost() == null || !("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))) {
				throw new IllegalArgumentException("not an http(s) URL with a host");
			}
		}
		catch (IllegalArgumentException ex) {
			throw new IllegalStateException("idp.account-deleted-url: " + ex.getMessage(), ex);
		}
		return configured.trim();
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
		RegisteredClient client = authenticated(request);
		if (client == null) {
			response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"account-erase\", charset=\"UTF-8\"");
			error(response, HttpServletResponse.SC_UNAUTHORIZED, "invalid_client");
			return;
		}
		UUID id = null;
		// the hint comes from the form body only, never from the URL
		String[] hintParameters = (request.getQueryString() == null && isForm(request))
				? request.getParameterValues("id_token_hint") : null;
		if (hintParameters != null && hintParameters.length == 1) {
			Jwt hint = this.hints.verified(hintParameters[0], this.hints.issuer(request));
			if (hint != null && client.getClientId().equals(hint.getAudience().get(0))) {
				id = userId(hint);
			}
		}
		if (id == null) {
			error(response, HttpServletResponse.SC_BAD_REQUEST, "invalid_request");
			return;
		}
		// false when the user is already gone: same answer, nothing queued
		this.deletion.delete(id, this.hints.issuer(request));

		Map<String, String> body = new LinkedHashMap<>();
		body.put("redirect", this.redirect);
		response.setStatus(HttpServletResponse.SC_OK);
		response.setContentType(MediaType.APPLICATION_JSON_VALUE);
		response.setCharacterEncoding(StandardCharsets.UTF_8.name());
		response.getWriter().write(JSON.writeValueAsString(body));
	}

	private static boolean isForm(HttpServletRequest request) {
		String type = request.getContentType();
		return type != null && MediaType.parseMediaType(type).isCompatibleWith(MediaType.APPLICATION_FORM_URLENCODED);
	}

	/** The registered client whose id and secret the Basic header carries (client_secret_basic only), else null. */
	private RegisteredClient authenticated(HttpServletRequest request) {
		String header = request.getHeader(HttpHeaders.AUTHORIZATION);
		if (header == null || header.length() < 7 || !header.regionMatches(true, 0, "Basic ", 0, 6)) {
			return null;
		}
		String id;
		String secret;
		try {
			String decoded = new String(Base64.getDecoder().decode(header.substring(6).trim()), StandardCharsets.UTF_8);
			int colon = decoded.indexOf(':');
			if (colon <= 0) {
				return null;
			}
			// RFC 6749 2.3.1: id and secret are form-urlencoded before the Base64
			id = URLDecoder.decode(decoded.substring(0, colon), StandardCharsets.UTF_8);
			secret = URLDecoder.decode(decoded.substring(colon + 1), StandardCharsets.UTF_8);
		}
		catch (IllegalArgumentException ex) {
			return null;
		}
		RegisteredClient client = this.clients.findByClientId(id);
		if (client == null || client.getClientSecret() == null
				|| !client.getClientAuthenticationMethods().contains(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)) {
			this.encoder.matches(secret, this.dummyHash);
			return null;
		}
		Instant expires = client.getClientSecretExpiresAt();
		if (!this.encoder.matches(secret, client.getClientSecret()) || (expires != null && expires.isBefore(Instant.now()))) {
			return null;
		}
		return client;
	}

	private static UUID userId(Jwt hint) {
		try {
			return UUID.fromString(hint.getSubject());
		}
		catch (IllegalArgumentException ex) {
			return null;
		}
	}

	private static void error(HttpServletResponse response, int status, String error) throws IOException {
		response.setStatus(status);
		response.setContentType(MediaType.APPLICATION_JSON_VALUE);
		response.setCharacterEncoding(StandardCharsets.UTF_8.name());
		response.getWriter().write("{\"error\":\"" + error + "\"}");
	}

}
