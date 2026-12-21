package com.tomato.live.auth;

import com.tomato.live.auth.AuthDtos.LoginRequest;
import com.tomato.live.auth.AuthDtos.RegisterRequest;
import com.tomato.live.auth.AuthDtos.TokenResponse;
import com.tomato.live.common.ApiException;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Sign-up and login. Admins are never self-registered; one is bootstrapped from env. */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private final UserRepository users;
    private final PasswordEncoder passwords;
    private final TokenService tokens;
    private final AuthProperties props;

    public AuthService(UserRepository users, PasswordEncoder passwords, TokenService tokens, AuthProperties props) {
        this.users = users;
        this.passwords = passwords;
        this.tokens = tokens;
        this.props = props;
    }

    @Transactional
    public TokenResponse register(RegisterRequest req) {
        Role role = Role.parse(req.role());
        if (role == Role.RESTAURANT && req.location() == null) {
            throw ApiException.badRequest("VALIDATION_ERROR", "location is required for restaurants");
        }
        UUID id = UUID.randomUUID();
        String email = req.email().trim().toLowerCase(Locale.ROOT);
        try {
            users.insertUser(id, role, req.name(), email, passwords.encode(req.password()),
                    req.location() == null ? null : req.location().lat(), req.location() == null ? null : req.location().lng());
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("EMAIL_TAKEN", "An account with this email already exists");
        }
        if (role == Role.RESTAURANT) {
            users.insertRestaurant(id, req.name(), req.location().lat(), req.location().lng());
        } else if (role == Role.RIDER) {
            users.insertRider(id, req.capacity() == null ? 2 : req.capacity());
        }
        return new TokenResponse(id, role.name(), tokens.issue(id, role));
    }

    public TokenResponse login(LoginRequest req) {
        var user = users.findByEmail(req.email().trim().toLowerCase(Locale.ROOT))
                .filter(u -> u.passwordHash() != null && passwords.matches(req.password(), u.passwordHash()))
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Wrong email or password"));
        return new TokenResponse(user.id(), user.role().name(), tokens.issue(user.id(), user.role()));
    }

    /** Creates the admin from ADMIN_EMAIL / ADMIN_PASSWORD on startup, once. */
    @EventListener(ApplicationReadyEvent.class)
    public void bootstrapAdmin() {
        if (props.adminEmail() == null || props.adminEmail().isBlank() || props.adminPassword() == null
                || props.adminPassword().isBlank()) {
            return;
        }
        String email = props.adminEmail().trim().toLowerCase(Locale.ROOT);
        if (users.findByEmail(email).isPresent()) {
            return;
        }
        try {
            users.insertUser(UUID.randomUUID(), Role.ADMIN, "Admin", email, passwords.encode(props.adminPassword()), null, null);
            log.info("Bootstrapped admin account {}", email);
        } catch (DuplicateKeyException ignored) {
            // another instance created it first
        }
    }
}
