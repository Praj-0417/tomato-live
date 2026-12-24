package com.tomato.live.auth;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import jakarta.servlet.DispatcherType;
import com.tomato.live.common.ErrorResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import tools.jackson.databind.json.JsonMapper;

/**
 * Stateless JWT security. Public: auth, webhook (signature-checked instead), eval hook
 * (only exists when EVAL_ENABLED=true), docs, health. Everything else needs a token;
 * role and ownership rules live in the services (each checks CurrentUser before acting);
 * the admin-only delay view also carries @PreAuthorize.
 */
@Configuration
@EnableMethodSecurity
@EnableConfigurationProperties(AuthProperties.class)
public class SecurityConfig {

    private static final java.util.regex.Pattern TRACK_PATH = java.util.regex.Pattern.compile("^/api/orders/[^/]+/track$");

    @Bean
    SecurityFilterChain api(HttpSecurity http, JsonMapper mapper) throws Exception {
        // EventSource cannot send headers, so the SSE track endpoint (only) also accepts ?access_token=
        DefaultBearerTokenResolver headerOnly = new DefaultBearerTokenResolver();
        DefaultBearerTokenResolver headerOrQuery = new DefaultBearerTokenResolver();
        headerOrQuery.setAllowUriQueryParameter(true);
        BearerTokenResolver tokenResolver = request -> TRACK_PATH.matcher(request.getRequestURI()).matches()
                ? headerOrQuery.resolve(request) : headerOnly.resolve(request);

        http.csrf(AbstractHttpConfigurer::disable)
                .cors(c -> {
                })
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a
                        .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                        .requestMatchers("/api/auth/**", "/api/payments/webhook", "/api/eval/**").permitAll()
                        .requestMatchers("/docs", "/docs/**", "/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll()
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info").permitAll()
                        .requestMatchers("/spike/**", "/error").permitAll()
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .anyRequest().authenticated())
                .oauth2ResourceServer(o -> o
                        .bearerTokenResolver(tokenResolver)
                        .jwt(j -> j.jwtAuthenticationConverter(roleConverter()))
                        .authenticationEntryPoint((req, res, ex) -> write(req, res, mapper, 401, "UNAUTHORIZED",
                                "Missing, invalid or expired bearer token"))
                        .accessDeniedHandler((req, res, ex) -> write(req, res, mapper, 403, "FORBIDDEN",
                                "Your role cannot perform this action")))
                .exceptionHandling(e -> e
                        .authenticationEntryPoint((req, res, ex) -> write(req, res, mapper, 401, "UNAUTHORIZED",
                                "Missing, invalid or expired bearer token"))
                        .accessDeniedHandler((req, res, ex) -> write(req, res, mapper, 403, "FORBIDDEN",
                                "Your role cannot perform this action")));
        return http.build();
    }

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(SecurityConfig.class);

    private static void write(jakarta.servlet.http.HttpServletRequest req, jakarta.servlet.http.HttpServletResponse res,
                              JsonMapper mapper, int status, String code, String message) throws java.io.IOException {
        if (res.isCommitted()) {
            return;
        }
        // 401s are mostly bots and expired tokens: INFO. A 403 (valid user, wrong role) is worth a WARN.
        if (status == 401) {
            log.info("{} {} -> {} {}", req.getMethod(), req.getRequestURI(), status, code);
        } else {
            log.warn("{} {} -> {} {}", req.getMethod(), req.getRequestURI(), status, code);
        }
        res.setStatus(status);
        res.setContentType(MediaType.APPLICATION_JSON_VALUE);
        res.getWriter().write(mapper.writeValueAsString(ErrorResponse.of(code, message, Map.of())));
    }

    private static Converter<Jwt, AbstractAuthenticationToken> roleConverter() {
        return jwt -> new JwtAuthenticationToken(jwt,
                List.of(new SimpleGrantedAuthority("ROLE_" + jwt.getClaimAsString(TokenService.ROLE_CLAIM))),
                jwt.getSubject());
    }

    @Bean
    SecretKey jwtKey(AuthProperties props) {
        return new SecretKeySpec(props.jwtSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    @Bean
    JwtDecoder jwtDecoder(SecretKey key) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(TokenService.ISSUER),
                new JwtClaimValidator<String>(TokenService.ROLE_CLAIM, r -> {
                    try {
                        Role.parse(r);
                        return true;
                    } catch (RuntimeException e) {
                        return false;
                    }
                })));
        return decoder;
    }

    @Bean
    JwtEncoder jwtEncoder(SecretKey key) {
        return new NimbusJwtEncoder(new ImmutableSecret<>(key));
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
