package com.javanix.idp;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;

/** The expired-authorization cleanup and the clients configured through Boot's properties. */
@SpringBootTest
class MaintenanceTest extends PostgresTestBase {

	@Autowired
	JdbcClient jdbc;

	@Autowired
	AuthorizationCleanup cleanup;

	@Autowired
	RegisteredClientRepository clients;

	// ---- cleanup -----------------------------------------------------------------------------------------------

	private void insertAuthorization(String id, OffsetDateTime createdAt, OffsetDateTime accessTokenExpiresAt) {
		this.jdbc.sql("""
				insert into oauth2_authorization
				  (id, registered_client_id, principal_name, authorization_grant_type, access_token_value, access_token_expires_at, created_at)
				values (?, 'rc', 'p', 'authorization_code', ?, ?, ?)""")
			.param(id)
			.param((accessTokenExpiresAt != null) ? "token" : null)
			.param(accessTokenExpiresAt)
			.param(createdAt)
			.update();
	}

	private boolean exists(String id) {
		return this.jdbc.sql("select count(*) from oauth2_authorization where id = ?").param(id).query(Long.class).single() == 1L;
	}

	@Test
	void cleanupDeletesOnlyAuthorizationsOlderThanTheRetention() {
		String tag = "cleanup-" + UUID.randomUUID() + "-";
		OffsetDateTime now = OffsetDateTime.now();
		insertAuthorization(tag + "old", now.minusDays(3), now.minusDays(2));
		insertAuthorization(tag + "recently-expired", now.minusHours(2), now.minusMinutes(30));
		insertAuthorization(tag + "valid", now.minusMinutes(5), now.plusHours(1));
		insertAuthorization(tag + "pending-old", now.minusDays(3), null);
		insertAuthorization(tag + "pending-fresh", now.minusMinutes(1), null);

		int deleted = this.cleanup.deleteExpired();

		assertThat(deleted).isGreaterThanOrEqualTo(2);
		assertThat(exists(tag + "old")).isFalse();
		assertThat(exists(tag + "pending-old")).isFalse();
		assertThat(exists(tag + "recently-expired")).isTrue();
		assertThat(exists(tag + "valid")).isTrue();
		assertThat(exists(tag + "pending-fresh")).isTrue();
	}

	// ---- clients from configuration ---------------------------------------------------------------------------

	@Test
	void configuredClientsAreRegisteredAsIntended() {
		for (String id : List.of("app", "public-spa", "consent-app", "machine")) {
			assertThat(this.clients.findByClientId(id)).as(id).isNotNull();
		}
		assertThat(this.clients.findByClientId("public-spa").getClientAuthenticationMethods())
			.containsExactly(ClientAuthenticationMethod.NONE);
		assertThat(this.clients.findByClientId("app").getTokenSettings().isReuseRefreshTokens()).isFalse();
		assertThat(this.clients.findByClientId("app").getClientSettings().isRequireProofKey()).isTrue();
		assertThat(this.clients.findByClientId("consent-app").getClientSettings().isRequireAuthorizationConsent()).isTrue();
	}

}
