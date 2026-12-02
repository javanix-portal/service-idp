package com.javanix.idp;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.security.oauth2.client.userinfo.DefaultOAuth2UserService;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.stereotype.Component;

/**
 * Maps an upstream login to an internal user. The returned principal is named by the internal id (attribute "uid"),
 * so the issued token {@code sub} is the internal id, not the upstream one. The upstream attributes (including
 * GitHub's numeric "id") stay on the principal, which is where the {@code github_id} claim comes from.
 */
@Component
class InternalUserService implements OAuth2UserService<OAuth2UserRequest, OAuth2User> {

	private final DefaultOAuth2UserService upstream = new DefaultOAuth2UserService();

	private final UserDirectory users;

	InternalUserService(UserDirectory users) {
		this.users = users;
	}

	@Override
	public OAuth2User loadUser(OAuth2UserRequest request) throws OAuth2AuthenticationException {
		return map(request.getClientRegistration().getRegistrationId(), this.upstream.loadUser(request));
	}

	/** The mapping itself, separate from the upstream call so it can be tested without a network. */
	OAuth2User map(String type, OAuth2User external) {
		Object externalId = external.getAttributes().get("id");
		if (externalId == null) {
			throw new OAuth2AuthenticationException(new OAuth2Error("invalid_user_info", "no stable id from " + type, null));
		}
		UserDirectory.UserRef user = this.users.findOrCreate(type, String.valueOf(externalId));
		if (user.disabled()) {
			throw new OAuth2AuthenticationException(new OAuth2Error("access_denied", "user is disabled", null));
		}
		Map<String, Object> attributes = new LinkedHashMap<>(external.getAttributes());
		attributes.put("uid", user.id().toString());
		return new DefaultOAuth2User(external.getAuthorities(), attributes, "uid");
	}

}
