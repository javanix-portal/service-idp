package com.javanix.idp;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Internal users and their upstream credentials. No auto-linking between credential types. */
@Component
class UserDirectory {

	record UserRef(UUID id, boolean disabled) {
	}

	private final JdbcClient jdbc;

	private final TransactionTemplate tx;

	UserDirectory(JdbcClient jdbc, PlatformTransactionManager transactionManager) {
		this.jdbc = jdbc;
		this.tx = new TransactionTemplate(transactionManager);
	}

	Optional<UserRef> find(String type, String externalId) {
		return this.jdbc.sql("""
				select u.id, u.disabled_at from users u
				join credentials c on c.user_id = u.id
				where c.type = ? and c.external_id = ?""")
			.param(type)
			.param(externalId)
			.query((rs, i) -> new UserRef(rs.getObject("id", UUID.class),
					rs.getObject("disabled_at", OffsetDateTime.class) != null))
			.optional();
	}

	/** Returns the user holding this credential, creating user and credential on the first login. */
	UserRef findOrCreate(String type, String externalId) {
		return find(type, externalId).orElseGet(() -> {
			UUID id = UUID.randomUUID();
			this.tx.execute((status) -> {
				this.jdbc.sql("insert into users (id) values (?)").param(id).update();
				int inserted = this.jdbc
					.sql("insert into credentials (id, user_id, type, external_id) values (?, ?, ?, ?) "
							+ "on conflict (type, external_id) do nothing")
					.param(UUID.randomUUID())
					.param(id)
					.param(type)
					.param(externalId)
					.update();
				if (inserted == 0) {
					// lost a race with a concurrent first login: drop our user and use the winner's
					status.setRollbackOnly();
				}
				return null;
			});
			return find(type, externalId).orElseThrow();
		});
	}

}
