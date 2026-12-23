package com.richasingh.apigateway.admin.auth;

import com.richasingh.apigateway.admin.observability.LoginMetrics;
import com.richasingh.apigateway.admin.security.JwtConfiguration;
import com.richasingh.apigateway.admin.shared.security.PasswordPolicy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Admin authentication endpoints.
 *
 * <ul>
 *   <li>{@code POST /api/v1/auth/login}: public; exchanges a username and password for an access token.</li>
 *   <li>{@code GET /api/v1/auth/me}: needs a valid token; returns the identity inside it.</li>
 * </ul>
 *
 * <p>Every login attempt that reaches the login service is counted by result in {@link LoginMetrics}.
 */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AdminLoginService loginService;
    private final LoginMetrics metrics;

    public AuthController(AdminLoginService loginService, LoginMetrics metrics) {
        this.loginService = loginService;
        this.metrics = metrics;
    }

    @PostMapping("/login")
    public ResponseEntity<TokenResponse> login(@Valid @RequestBody LoginRequest request,
            HttpServletRequest httpRequest) {
        // The TCP peer address only: forwarded headers (X-Forwarded-For, ...) are deliberately not trusted.
        JwtTokenService.IssuedToken token;
        try {
            token = loginService.login(request.username(), request.password(), httpRequest.getRemoteAddr());
        } catch (RuntimeException ex) {
            metrics.record(failureResult(ex));
            throw ex;
        }
        metrics.record(LoginMetrics.Result.SUCCESS);
        // Tokens must not be cached by browsers or proxies (RFC 6749 section 5.1).
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(TokenResponse.bearer(token));
    }

    private static LoginMetrics.Result failureResult(RuntimeException ex) {
        return switch (ex) {
            case BadCredentialsException e -> LoginMetrics.Result.INVALID_CREDENTIALS;
            case AccountLockedException e -> LoginMetrics.Result.LOCKED;
            case LoginRateLimitedException e -> LoginMetrics.Result.THROTTLED;
            case LoginCapacityExceededException e -> LoginMetrics.Result.CAPACITY;
            case LoginUnavailableException e -> LoginMetrics.Result.UNAVAILABLE;
            case PasswordPolicy.PasswordTooLongException e -> LoginMetrics.Result.REJECTED;
            default -> LoginMetrics.Result.UNAVAILABLE;
        };
    }

    @GetMapping("/me")
    public CurrentAdminResponse me(@AuthenticationPrincipal Jwt jwt) {
        List<String> roles = jwt.getClaimAsStringList(JwtConfiguration.ROLES_CLAIM);
        return new CurrentAdminResponse(jwt.getSubject(), jwt.getClaimAsString(JwtConfiguration.USERNAME_CLAIM),
                roles == null ? List.of() : roles, jwt.getExpiresAt());
    }
}
