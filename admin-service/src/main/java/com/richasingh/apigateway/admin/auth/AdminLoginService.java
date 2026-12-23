package com.richasingh.apigateway.admin.auth;

import com.richasingh.apigateway.admin.adminuser.AdminUser;
import com.richasingh.apigateway.admin.adminuser.AdminUserRepository;
import com.richasingh.apigateway.admin.security.LogIdentifiers;
import com.richasingh.apigateway.admin.shared.security.PasswordPolicy;
import java.time.Clock;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.InternalAuthenticationServiceException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.AuthenticationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Admin login: throttling, capacity control, attempt reservation, password verification and token issue.
 *
 * <p>Order of checks (request validation and the body-size limit run before this service):
 * <ol>
 *   <li>Password length in UTF-8 bytes (BCrypt's 72-byte limit), repeated here so an over-long password can
 *       never reach BCrypt.</li>
 *   <li>Per-client-IP throttle ({@link LoginRateLimiter}): 429 when exceeded.</li>
 *   <li>A password-check permit ({@link PasswordCheckLimiter}): 503 when none is free. Held only while the
 *       reservation and the BCrypt check run, and released in every outcome (try-with-resources).</li>
 *   <li>Atomic attempt reservation in Redis ({@link LoginAttemptService#reserve(String)}). A locked username gets
 *       429 with no BCrypt check, so at most {@code max-attempts} password checks happen per counter lifetime.</li>
 *   <li>Password verification through Spring Security's {@link AuthenticationManager}.</li>
 *   <li>Failure: the reservation stays counted. Attempts below the threshold get 401; the attempt that reached
 *       the threshold gets 429 and writes the lockout record to {@code admin_users}.</li>
 *   <li>Success (also on the last reserved attempt): clear the Redis counter, record the login (which clears any
 *       lockout record), issue a JWT. Database errors here become 503.</li>
 * </ol>
 * Unknown usernames, wrong passwords and disabled accounts all produce the same {@link BadCredentialsException}.
 * Passwords and tokens are never logged; usernames appear only as {@link LogIdentifiers HMAC identifiers}.
 */
@Service
public class AdminLoginService {

    private static final Logger log = LoggerFactory.getLogger(AdminLoginService.class);

    /** The single message for every credential failure. */
    public static final String INVALID_CREDENTIALS = "Invalid username or password";

    private final AuthenticationManager authenticationManager;
    private final LoginRateLimiter rateLimiter;
    private final PasswordCheckLimiter passwordCheckLimiter;
    private final LoginAttemptService loginAttempts;
    private final AdminUserRepository adminUsers;
    private final JwtTokenService tokens;
    private final LogIdentifiers logIdentifiers;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public AdminLoginService(AuthenticationManager authenticationManager, LoginRateLimiter rateLimiter,
            PasswordCheckLimiter passwordCheckLimiter, LoginAttemptService loginAttempts,
            AdminUserRepository adminUsers, JwtTokenService tokens, LogIdentifiers logIdentifiers,
            PlatformTransactionManager transactionManager, Clock clock) {
        this.authenticationManager = authenticationManager;
        this.rateLimiter = rateLimiter;
        this.passwordCheckLimiter = passwordCheckLimiter;
        this.loginAttempts = loginAttempts;
        this.adminUsers = adminUsers;
        this.tokens = tokens;
        this.logIdentifiers = logIdentifiers;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /**
     * @param remoteAddress the TCP peer address of the request (forwarded headers are not trusted)
     * @return a signed access token for the administrator
     * @throws PasswordPolicy.PasswordTooLongException if the password exceeds 72 UTF-8 bytes
     * @throws LoginRateLimitedException               if the client IP sent too many login requests
     * @throws LoginCapacityExceededException          if every password-check slot is busy
     * @throws AccountLockedException                  if the username is locked, or this attempt locked it
     * @throws BadCredentialsException                 for any credential failure below the threshold
     * @throws LoginUnavailableException               if Redis or the database cannot be reached
     */
    public JwtTokenService.IssuedToken login(String username, String password, String remoteAddress) {
        PasswordPolicy.requireFitsBcrypt(password);
        String normalizedUsername = AdminUser.normalizeUsername(username);
        String logId = logIdentifiers.forUsername(normalizedUsername);

        rateLimiter.check(remoteAddress);

        Instant attemptStartedAt;
        LoginAttemptService.Reservation reservation;
        boolean passwordMatches;
        // The permit covers only the reservation and the BCrypt check, and is released in every outcome.
        try (PasswordCheckLimiter.Permit permit = passwordCheckLimiter.acquire()) {
            attemptStartedAt = clock.instant();
            reservation = loginAttempts.reserve(normalizedUsername);
            if (!reservation.granted()) {
                log.info("Admin login rejected for {}: username is locked", logId);
                throw new AccountLockedException(reservation.remaining());
            }
            passwordMatches = passwordMatches(normalizedUsername, password);
        }
        if (!passwordMatches) {
            throw failure(normalizedUsername, logId, reservation, attemptStartedAt);
        }

        loginAttempts.reset(normalizedUsername);
        AdminUser admin = recordSuccessfulLogin(normalizedUsername);
        log.info("Admin login succeeded for {}", logId);
        return tokens.issue(admin);
    }

    /**
     * @return true if the password is correct (and the account enabled); false for any credential failure
     */
    private boolean passwordMatches(String normalizedUsername, String password) {
        try {
            authenticationManager.authenticate(
                    UsernamePasswordAuthenticationToken.unauthenticated(normalizedUsername, password));
            return true;
        } catch (InternalAuthenticationServiceException ex) {
            // Infrastructure failure while loading the user (for example the database is down), not a bad password.
            throw new LoginUnavailableException(ex);
        } catch (AuthenticationException ex) {
            return false;
        }
    }

    private RuntimeException failure(String normalizedUsername, String logId,
            LoginAttemptService.Reservation reservation, Instant attemptStartedAt) {
        if (reservation.status() == LoginAttemptService.ReservationStatus.RESERVED_LAST) {
            log.warn("Admin login for {} locked after {} failed attempts", logId, reservation.attempt());
            recordLockoutInDatabase(normalizedUsername, logId, reservation, attemptStartedAt);
            return new AccountLockedException(reservation.remaining());
        }
        log.info("Admin login failed for {} (attempt {})", logId, reservation.attempt());
        return new BadCredentialsException(INVALID_CREDENTIALS);
    }

    private AdminUser recordSuccessfulLogin(String normalizedUsername) {
        try {
            return transactions.execute(status -> {
                AdminUser found = adminUsers.findByUsername(normalizedUsername)
                        .orElseThrow(() -> new BadCredentialsException(INVALID_CREDENTIALS));
                found.recordSuccessfulLogin(clock.instant());
                return found;
            });
        } catch (DataAccessException | TransactionException ex) {
            throw new LoginUnavailableException(ex);
        }
    }

    /**
     * Lasting record of the lockout, for existing accounts only. Redis stays the authority for "locked now".
     *
     * <p>The row is locked while it is checked and written. If a successful login was recorded after this attempt
     * was reserved, that login already cleared the Redis lock, so no lockout is written (it would be stale). A
     * database error here is logged and does not change the response.
     */
    private void recordLockoutInDatabase(String normalizedUsername, String logId,
            LoginAttemptService.Reservation reservation, Instant attemptStartedAt) {
        Instant lockedUntil = clock.instant().plus(reservation.remaining());
        try {
            transactions.executeWithoutResult(status -> adminUsers.findLockedByUsername(normalizedUsername)
                    .filter(admin -> admin.getLastLoginAt() == null || admin.getLastLoginAt().isBefore(attemptStartedAt))
                    .ifPresent(admin -> admin.recordLockout((int) reservation.attempt(), lockedUntil)));
        } catch (DataAccessException | TransactionException ex) {
            log.warn("Could not record the lockout of {} in admin_users ({}); the Redis lockout is still active",
                    logId, ex.getClass().getSimpleName());
        }
    }
}
