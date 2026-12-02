package com.javanix.idp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest
class UserDirectoryTest extends PostgresTestBase {

	@Autowired
	UserDirectory users;

	@Autowired
	JdbcClient jdbc;

	@Test
	void firstLoginCreatesAUserAndLaterLoginsReturnTheSame() {
		String external = "ud-" + UUID.randomUUID();
		UserDirectory.UserRef first = this.users.findOrCreate("github", external);
		UserDirectory.UserRef again = this.users.findOrCreate("github", external);
		assertThat(again.id()).isEqualTo(first.id());
		assertThat(first.disabled()).isFalse();
		assertThat(this.jdbc.sql("select count(*) from credentials where external_id = ?").param(external).query(Long.class).single())
			.isEqualTo(1L);
	}

	@Test
	void differentUpstreamIdsGetDifferentUsers() {
		UserDirectory.UserRef a = this.users.findOrCreate("github", "ud-a-" + UUID.randomUUID());
		UserDirectory.UserRef b = this.users.findOrCreate("github", "ud-b-" + UUID.randomUUID());
		assertThat(a.id()).isNotEqualTo(b.id());
	}

	@Test
	void concurrentFirstLoginsCreateExactlyOneUser() throws Exception {
		String external = "ud-race-" + UUID.randomUUID();
		int threads = 8;
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		CountDownLatch start = new CountDownLatch(1);
		List<Future<UUID>> results = new ArrayList<>();
		for (int i = 0; i < threads; i++) {
			results.add(pool.submit(() -> {
				start.await();
				return this.users.findOrCreate("github", external).id();
			}));
		}
		start.countDown();
		Set<UUID> ids = new HashSet<>();
		for (Future<UUID> result : results) {
			ids.add(result.get());
		}
		pool.shutdown();
		assertThat(ids).hasSize(1);
		assertThat(this.jdbc.sql("select count(*) from credentials where external_id = ?").param(external).query(Long.class).single())
			.isEqualTo(1L);
		// the users inserted by the losers were rolled back: no user without a credential
		assertThat(this.jdbc.sql("select count(*) from users u where not exists (select 1 from credentials c where c.user_id = u.id)")
			.query(Long.class)
			.single()).isZero();
	}

	@Test
	void disabledUsersAreReported() {
		String external = "ud-disabled-" + UUID.randomUUID();
		UserDirectory.UserRef user = this.users.findOrCreate("github", external);
		this.jdbc.sql("update users set disabled_at = now() where id = ?").param(user.id()).update();
		assertThat(this.users.find("github", external)).get().extracting(UserDirectory.UserRef::disabled).isEqualTo(true);
	}

	@Test
	void onlyKnownCredentialTypesAreAccepted() {
		assertThatThrownBy(() -> this.users.findOrCreate("google", "x-" + UUID.randomUUID()))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

}
