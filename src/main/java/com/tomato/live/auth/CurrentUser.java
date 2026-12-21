package com.tomato.live.auth;

import com.tomato.live.common.ApiException;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;

/** The authenticated caller, read from the verified JWT (sub = user id, role claim). */
public record CurrentUser(UUID id, Role role) {

    public boolean is(Role r) {
        return role == r;
    }

    public boolean isAdmin() {
        return role == Role.ADMIN;
    }

    public static CurrentUser get() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof Jwt jwt)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Missing or invalid bearer token");
        }
        return new CurrentUser(UUID.fromString(jwt.getSubject()), Role.parse(jwt.getClaimAsString(TokenService.ROLE_CLAIM)));
    }
}
