package com.ust.wallet.web;

import com.ust.wallet.config.AppProperties;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Deliberately a stub (see README): users send X-User-Id, admins send X-Admin-Token. */
@Component
public class Auth {
    private final AppProperties props;

    public Auth(AppProperties props) {
        this.props = props;
    }

    public long caller(String xUserId) {
        if (xUserId == null || !xUserId.matches("\\d{1,18}")) {
            throw ApiException.unauthenticated("send your user id in the X-User-Id header");
        }
        return Long.parseLong(xUserId);
    }

    public boolean isAdmin(String token) {
        return token != null && MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), props.adminToken().getBytes(StandardCharsets.UTF_8));
    }

    public long admin(String token) {
        if (token == null || !MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), props.adminToken().getBytes(StandardCharsets.UTF_8))) {
            throw ApiException.unauthenticated("admin token required");
        }
        return AppProperties.ADMIN_USER_ID;
    }
}
