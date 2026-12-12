package com.javanix.idp;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;

/**
 * OIDC Back-Channel Logout 1.0, the OP side: when a user signs out, every client with a configured back-channel logout
 * URI gets a signed {@code logout_token} (form-encoded POST) so it can end its own sessions of that user. Which clients
 * hold a session is unknown here (the authorization rows are purged after a day, the apps keep sessions for 30 days),
 * so every configured client is told and a client without a session simply ignores it.
 * <p>
 * Best effort and asynchronous: the browser's logout never waits for it and a failing or unreachable client only
 * produces a warning (client key and status, never the token or the subject). One retry after a failure.
 */
class BackchannelLogout {

	/** The ClientSettings name under which a client's URI is carried. */
	static final String URI_SETTING = "settings.client.backchannel-logout-uri";

	static final String EVENT = "http://schemas.openid.net/event/backchannel-logout";

	/**
	 * Extra event of an account-deletion token: the user's account no longer exists, so the client erases that user's
	 * data. The same token also carries {@link #EVENT}, so a receiver that only knows back-channel logout still ends the
	 * sessions and answers 2xx.
	 */
	static final String ACCOUNT_DELETED_EVENT = "urn:javanix-portal:event:account-deleted";

	private static final Logger log = LoggerFactory.getLogger(BackchannelLogout.class);

	private static final Duration TIMEOUT = Duration.ofSeconds(3);

	private static final Duration TOKEN_LIFETIME = Duration.ofMinutes(2);

	private final RegisteredClientRepository clients;

	private final List<String> clientKeys;

	private final NimbusJwtEncoder encoder;

	private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();

	BackchannelLogout(RegisteredClientRepository clients, Map<String, String> uris, JWKSource<SecurityContext> keys) {
		this.clients = clients;
		this.clientKeys = List.copyOf(uris.keySet());
		this.encoder = new NimbusJwtEncoder(keys);
	}

	/** A configured URI must be http(s) with a host; anything else fails startup rather than silently never firing. */
	static URI validated(String clientKey, String value) {
		try {
			URI uri = URI.create(value);
			if (uri.getHost() == null || !("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))) {
				throw new IllegalArgumentException("not an http(s) URL with a host");
			}
			return uri;
		}
		catch (IllegalArgumentException ex) {
			throw new IllegalStateException("idp.backchannel-logout-uris." + clientKey + ": " + ex.getMessage(), ex);
		}
	}

	/** Tells every client with a configured URI that {@code sub} signed out. Returns when the requests are started. */
	void notifyClients(String sub, String issuer) {
		for (String key : this.clientKeys) {
			RegisteredClient client = this.clients.findById(key);
			if (client == null || !(client.getClientSettings().getSetting(URI_SETTING) instanceof String uri)) {
				continue;
			}
			try {
				send(key, URI.create(uri), logoutToken(client.getClientId(), sub, issuer), true);
			}
			catch (RuntimeException ex) {
				log.warn("Back-channel logout to client {} not sent: {}", key, ex.getClass().getSimpleName());
			}
		}
	}

	String logoutToken(String clientId, String sub, String issuer) {
		return token(clientId, sub, issuer, Map.of(EVENT, Map.of()));
	}

	/** A logout token that also carries the account-deleted event. */
	String accountDeletedToken(String clientId, String sub, String issuer) {
		return token(clientId, sub, issuer, Map.of(EVENT, Map.of(), ACCOUNT_DELETED_EVENT, Map.of()));
	}

	/** Keys of the clients that have a back-channel URI. */
	List<String> clientKeys() {
		return this.clientKeys;
	}

	/**
	 * Sends the account-deletion token to one client and waits for the answer. True when the client answered 2xx, or when
	 * there is nobody to tell (client removed or without a URI since the notice was queued); false when it is down.
	 */
	boolean deliverAccountDeleted(String clientKey, String sub, String issuer) {
		RegisteredClient client = this.clients.findById(clientKey);
		if (client == null || !(client.getClientSettings().getSetting(URI_SETTING) instanceof String uri)) {
			return true;
		}
		try {
			HttpRequest request = request(URI.create(uri), accountDeletedToken(client.getClientId(), sub, issuer));
			return this.http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() / 100 == 2;
		}
		catch (java.io.IOException | RuntimeException ex) {
			log.warn("Account deletion notice to client {} failed: {}", clientKey, ex.getClass().getSimpleName());
			return false;
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	private String token(String clientId, String sub, String issuer, Map<String, Object> events) {
		Instant now = Instant.now();
		JwtClaimsSet claims = JwtClaimsSet.builder()
			.issuer(issuer)
			.audience(List.of(clientId))
			.issuedAt(now)
			.expiresAt(now.plus(TOKEN_LIFETIME))
			.id(UUID.randomUUID().toString())
			.subject(sub)
			.claim("events", events)
			.build();
		JwsHeader header = JwsHeader.with(SignatureAlgorithm.RS256).type("logout+jwt").build();
		return this.encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
	}

	private static HttpRequest request(URI uri, String token) {
		return HttpRequest.newBuilder(uri)
			.timeout(TIMEOUT)
			.header("Content-Type", "application/x-www-form-urlencoded")
			.header("Cache-Control", "no-store")
			.POST(HttpRequest.BodyPublishers.ofString("logout_token=" + URLEncoder.encode(token, StandardCharsets.UTF_8)))
			.build();
	}

	private void send(String key, URI uri, String token, boolean retry) {
		HttpRequest request = request(uri, token);
		CompletableFuture<HttpResponse<Void>> future = this.http.sendAsync(request, HttpResponse.BodyHandlers.discarding());
		future.whenComplete((response, error) -> {
			boolean ok = error == null && response.statusCode() / 100 == 2;
			if (ok) {
				return;
			}
			String why = (error != null) ? error.getClass().getSimpleName() : "status " + response.statusCode();
			if (retry) {
				send(key, uri, token, false);
			}
			else {
				log.warn("Back-channel logout to client {} failed: {}", key, why);
			}
		});
	}

}
