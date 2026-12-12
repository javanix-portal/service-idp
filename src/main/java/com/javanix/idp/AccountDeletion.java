package com.javanix.idp;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Erasure of a user's identity (GDPR Art. 17) and the fan-out that tells the apps to erase theirs.
 * <p>
 * In one transaction: the user's authorizations and consents, credentials (the GitHub id) and the user row go, and one
 * {@code account_deletion_notice} row per client with a back-channel URI is queued. The ids are random UUIDs that are
 * never reused, and a later GitHub login of the same person creates a new user with a new {@code sub}. Afterwards each
 * client gets a signed logout token that also carries the account-deleted event ({@link BackchannelLogout}); a notice
 * row stays until that client answers 2xx and is retried every few minutes, so an app that is down during a rollout still
 * learns of it. The audit trail is a counter and a log line without any identifier; nothing personal is kept.
 */
@Component
class AccountDeletion {

	private static final Log logger = LogFactory.getLog(AccountDeletion.class);

	/** How long a client is retried before its notice is dropped with a warning. */
	static final Duration NOTICE_RETENTION = Duration.ofDays(30);

	private record Notice(UUID sub, String clientKey, String issuer) {
	}

	private final JdbcClient jdbc;

	private final TransactionTemplate tx;

	private final BackchannelLogout backchannel;

	private final Counter deleted;

	AccountDeletion(JdbcClient jdbc, PlatformTransactionManager transactionManager, BackchannelLogout backchannel,
			MeterRegistry meters) {
		this.jdbc = jdbc;
		this.tx = new TransactionTemplate(transactionManager);
		this.backchannel = backchannel;
		this.deleted = Counter.builder("idp.accounts.deleted").description("Accounts erased at the IdP").register(meters);
	}

	/**
	 * Erases the user and queues the notices. Idempotent: false (and nothing queued) when there is no such user. The
	 * notices are delivered in the background, the caller does not wait for the apps.
	 */
	boolean delete(UUID id, String issuer) {
		boolean erased = Boolean.TRUE.equals(this.tx.execute((status) -> {
			String sub = id.toString();
			this.jdbc.sql("delete from oauth2_authorization where principal_name = ?").param(sub).update();
			this.jdbc.sql("delete from oauth2_authorization_consent where principal_name = ?").param(sub).update();
			this.jdbc.sql("delete from credentials where user_id = ?").param(id).update();
			if (this.jdbc.sql("delete from users where id = ?").param(id).update() == 0) {
				return false;
			}
			for (String clientKey : this.backchannel.clientKeys()) {
				this.jdbc.sql("insert into account_deletion_notice (sub, client_key, issuer) values (?, ?, ?) "
						+ "on conflict do nothing")
					.param(id)
					.param(clientKey)
					.param(issuer)
					.update();
			}
			return true;
		}));
		if (erased) {
			this.deleted.increment();
			logger.info("Account erased, notices queued for " + this.backchannel.clientKeys().size() + " client(s)");
			CompletableFuture.runAsync(this::deliverPending);
		}
		return erased;
	}

	@Scheduled(fixedDelay = 5, initialDelay = 1, timeUnit = TimeUnit.MINUTES)
	void scheduled() {
		try {
			deliverPending();
		}
		catch (RuntimeException ex) {
			logger.warn("Account deletion notices failed", ex);
		}
	}

	/** Tries every queued notice once; delivered ones are removed. Returns how many were delivered. Safe to overlap. */
	int deliverPending() {
		List<String> expired = this.jdbc
			.sql("delete from account_deletion_notice where created_at < now() - make_interval(secs => ?) returning client_key")
			.param(NOTICE_RETENTION.toSeconds())
			.query(String.class)
			.list();
		for (String clientKey : expired) {
			// the app was unreachable for the whole retention: its data of that user needs manual removal
			logger.warn("Dropped an account deletion notice for client " + clientKey + " after "
					+ NOTICE_RETENTION.toDays() + " days without an answer; erase that user's data in the app by hand");
		}
		List<Notice> pending = this.jdbc.sql("select sub, client_key, issuer from account_deletion_notice order by created_at")
			.query((rs, i) -> new Notice(rs.getObject("sub", UUID.class), rs.getString("client_key"), rs.getString("issuer")))
			.list();
		int delivered = 0;
		for (Notice notice : pending) {
			String where = "sub = ? and client_key = ?";
			if (this.backchannel.deliverAccountDeleted(notice.clientKey(), notice.sub().toString(), notice.issuer())) {
				this.jdbc.sql("delete from account_deletion_notice where " + where).param(notice.sub()).param(notice.clientKey()).update();
				delivered++;
			}
			else {
				this.jdbc.sql("update account_deletion_notice set attempts = attempts + 1 where " + where)
					.param(notice.sub())
					.param(notice.clientKey())
					.update();
			}
		}
		return delivered;
	}

}
