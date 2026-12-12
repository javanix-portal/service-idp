package com.javanix.idp;

import java.util.List;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

/**
 * Verification of an {@code id_token_hint} against this server's own keys, shared by {@link RpLogoutFilter} and
 * {@link AccountEraseFilter}. A hint counts when its signature verifies (the decoder must not check expiry), the
 * issuer is this server and there is exactly one {@code aud}; an access token (it has a {@code scope} claim) never
 * counts. Whether {@code aud} is a registered client is the caller's check.
 */
final class IdTokenHint {

	private final NimbusJwtDecoder decoder;

	private final String configuredIssuer;

	IdTokenHint(NimbusJwtDecoder decoder, String configuredIssuer) {
		this.decoder = decoder;
		this.configuredIssuer = configuredIssuer;
	}

	/** The hint when it is a signed ID token of this server for exactly one audience, else null. Expiry is not checked. */
	Jwt verified(HttpServletRequest request) {
		return verified(request.getParameter("id_token_hint"), issuer(request));
	}

	/** The same check for a token the caller took from somewhere else (for example a POST body). */
	Jwt verified(String token, String issuer) {
		if (token == null || token.isBlank()) {
			return null;
		}
		try {
			Jwt jwt = this.decoder.decode(token);
			List<String> audience = jwt.getAudience();
			// access tokens carry a scope claim; only an ID token counts as a hint
			boolean idToken = audience != null && audience.size() == 1 && jwt.getSubject() != null && !jwt.hasClaim("scope");
			return (idToken && issuer.equals(jwt.getIssuer() != null ? jwt.getIssuer().toString() : null)) ? jwt : null;
		}
		catch (JwtException ex) {
			return null;
		}
	}

	/** The issuer of the tokens: the configured one, else derived from the request, as the library does. */
	String issuer(HttpServletRequest request) {
		return issuer(this.configuredIssuer, request);
	}

	static String issuer(String configuredIssuer, HttpServletRequest request) {
		return (configuredIssuer != null) ? configuredIssuer
				: ServletUriComponentsBuilder.fromContextPath(request).build().toUriString();
	}

}
