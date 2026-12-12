package com.javanix.idp;

import java.io.IOException;
import java.util.UUID;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * A login session whose user no longer exists (the account was erased, for example through {@code /account/erase}, which
 * cannot end the browser's session) must not be usable: no token may be issued for a deleted {@code sub}. When the
 * session principal's {@code users} row is gone the session is invalidated and the request goes on anonymous, so the
 * chain starts the login again. One primary-key lookup, only for requests that carry a session login.
 */
class StaleSessionGuard extends OncePerRequestFilter {

	private final JdbcClient jdbc;

	StaleSessionGuard(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
		if (authentication instanceof OAuth2AuthenticationToken && !exists(authentication.getName())) {
			HttpSession session = request.getSession(false);
			if (session != null) {
				session.invalidate();
			}
			SecurityContextHolder.clearContext();
		}
		chain.doFilter(request, response);
	}

	private boolean exists(String name) {
		try {
			return this.jdbc.sql("select count(*) from users where id = ?").param(UUID.fromString(name)).query(Long.class).single() > 0;
		}
		catch (IllegalArgumentException ex) {
			return false;
		}
	}

}
