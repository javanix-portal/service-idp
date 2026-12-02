package com.javanix.idp;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Spring Authorization Server never deletes authorizations. This removes the ones whose newest timestamp (creation or
 * any token expiry) is older than one day. Safe to run on several replicas at once.
 */
@Component
class AuthorizationCleanup {

	private static final Log logger = LogFactory.getLog(AuthorizationCleanup.class);

	/** How long an authorization is kept after its newest timestamp. */
	static final Duration RETENTION = Duration.ofDays(1);

	private final JdbcClient jdbc;

	AuthorizationCleanup(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	@Scheduled(fixedDelay = 1, initialDelay = 1, timeUnit = TimeUnit.HOURS)
	void scheduled() {
		try {
			int deleted = deleteExpired();
			if (deleted > 0) {
				logger.info("Deleted " + deleted + " expired authorization(s)");
			}
		}
		catch (RuntimeException ex) {
			logger.warn("Authorization cleanup failed", ex);
		}
	}

	int deleteExpired() {
		return this.jdbc.sql("""
				delete from oauth2_authorization where greatest(
				    created_at,
				    coalesce(authorization_code_expires_at, timestamptz '-infinity'),
				    coalesce(access_token_expires_at, timestamptz '-infinity'),
				    coalesce(oidc_id_token_expires_at, timestamptz '-infinity'),
				    coalesce(refresh_token_expires_at, timestamptz '-infinity'),
				    coalesce(user_code_expires_at, timestamptz '-infinity'),
				    coalesce(device_code_expires_at, timestamptz '-infinity')
				) < now() - make_interval(secs => ?)""")
			.param(RETENTION.toSeconds())
			.update();
	}

}
