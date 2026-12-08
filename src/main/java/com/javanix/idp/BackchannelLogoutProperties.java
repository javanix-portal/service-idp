package com.javanix.idp;

import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code idp.backchannel-logout-uris.<clientKey>}: where a client wants the OIDC Back-Channel Logout notification. Kept
 * apart from Boot's client schema, which has no such field; the key is the client's internal id (the same key as in
 * {@code spring.security.oauth2.authorizationserver.client.<key>}). A client without an entry is never notified.
 */
@ConfigurationProperties("idp")
record BackchannelLogoutProperties(@DefaultValue Map<String, String> backchannelLogoutUris) {
}
