package com.javanix.idp;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** Production client secrets must be encoded; no Spring context needed. */
class ClientSecretCheckTest {

	@Test
	void acceptsEncodedAndMissingSecrets() {
		assertThatCode(() -> SecurityConfig.requireEncodedSecret("a", "{bcrypt}$2a$10$abcdefghijklmnopqrstuv")).doesNotThrowAnyException();
		assertThatCode(() -> SecurityConfig.requireEncodedSecret("public", null)).doesNotThrowAnyException();
	}

	@Test
	void rejectsNoopAndBareSecrets() {
		assertThatThrownBy(() -> SecurityConfig.requireEncodedSecret("a", "{noop}secret")).hasMessageContaining("'a'");
		assertThatThrownBy(() -> SecurityConfig.requireEncodedSecret("b", "secret")).isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> SecurityConfig.requireEncodedSecret("c", "{bcrypt}")).isInstanceOf(IllegalStateException.class);
	}

}
