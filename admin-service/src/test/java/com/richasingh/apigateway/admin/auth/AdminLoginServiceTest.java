package com.richasingh.apigateway.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.richasingh.apigateway.admin.adminuser.AdminRole;
import com.richasingh.apigateway.admin.adminuser.AdminUser;
import com.richasingh.apigateway.admin.adminuser.AdminUserRepository;
import com.richasingh.apigateway.admin.auth.LoginAttemptService.Reservation;
import com.richasingh.apigateway.admin.auth.LoginAttemptService.ReservationStatus;
import com.richasingh.apigateway.admin.security.AdminSecurityProperties;
import com.richasingh.apigateway.admin.security.LogIdentifiers;
import com.richasingh.apigateway.admin.security.PasswordAuthenticationConfiguration;
import com.richasingh.apigateway.admin.shared.security.PasswordPolicy;
import com.richasingh.apigateway.admin.support.TestSecurityProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.InternalAuthenticationServiceException;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Login decisions with mocked Redis/database collaborators, a real {@link PasswordCheckLimiter} (4 permits, no
 * waiting) and a fixed clock.
 */
@ExtendWith(OutputCaptureExtension.class)
class AdminLoginServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final Duration FIFTEEN_MINUTES = Duration.ofMinutes(15);
    private static final String IP = "10.1.2.3";
    private static final int PERMITS = 4;

    private final AdminSecurityProperties properties =
            TestSecurityProperties.defaults().passwordChecks(PERMITS, Duration.ZERO).build();
    private final AuthenticationManager authenticationManager = mock(AuthenticationManager.class);
    private final LoginRateLimiter rateLimiter = mock(LoginRateLimiter.class);
    private final PasswordCheckLimiter limiter = new PasswordCheckLimiter(properties);
    private final LoginAttemptService loginAttempts = mock(LoginAttemptService.class);
    private final AdminUserRepository adminUsers = mock(AdminUserRepository.class);
    private final JwtTokenService tokens = mock(JwtTokenService.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    private final AdminLoginService service = service(authenticationManager);

    private final AdminUser richa = new AdminUser("richa", "$2a$04$hash", AdminRole.ADMIN);
    private final JwtTokenService.IssuedToken issued =
            new JwtTokenService.IssuedToken("token-value", NOW.plus(FIFTEEN_MINUTES), FIFTEEN_MINUTES);

    private static Reservation reserved(int attempt) {
        return new Reservation(attempt, ReservationStatus.RESERVED, FIFTEEN_MINUTES);
    }

    private static Reservation reservedLast() {
        return new Reservation(5, ReservationStatus.RESERVED_LAST, FIFTEEN_MINUTES);
    }

    // ---- success ----------------------------------------------------------------------------------------------

    @Test
    void successResetsTheCounterRecordsTheLoginAndIssuesAToken() {
        when(loginAttempts.reserve("richa")).thenReturn(reserved(1));
        when(adminUsers.findByUsername("richa")).thenReturn(Optional.of(richa));
        when(tokens.issue(richa)).thenReturn(issued);
        richa.recordLockout(3, NOW.minusSeconds(60));

        JwtTokenService.IssuedToken result = service.login("  Richa ", "correct-password", IP);

        assertThat(result).isSameAs(issued);
        verify(rateLimiter).check(IP);
        verify(loginAttempts).reset("richa");
        assertThat(richa.getLastLoginAt()).isEqualTo(NOW);
        assertThat(richa.getFailedLoginAttempts()).isZero();
        assertThat(richa.getLockedUntil()).isNull();
        assertAllPermitsFree();
    }

    @Test
    void correctPasswordOnTheFifthReservedAttemptSucceedsClearsRedisAndLeavesNoLockoutRecord() {
        when(loginAttempts.reserve("richa")).thenReturn(reservedLast());
        when(adminUsers.findByUsername("richa")).thenReturn(Optional.of(richa));
        when(tokens.issue(richa)).thenReturn(issued);

        assertThat(service.login("richa", "correct-password", IP)).isSameAs(issued);

        verify(loginAttempts).reset("richa");
        verify(adminUsers, never()).findLockedByUsername(anyString());
        assertThat(richa.getFailedLoginAttempts()).isZero();
        assertThat(richa.getLockedUntil()).isNull();
    }

    // ---- failures ---------------------------------------------------------------------------------------------

    @Test
    void wrongPasswordBelowTheThresholdIs401AndWritesNothingToTheDatabase() {
        when(loginAttempts.reserve("richa")).thenReturn(reserved(2));
        when(authenticationManager.authenticate(any())).thenThrow(new BadCredentialsException("Bad credentials"));

        assertThatThrownBy(() -> service.login("richa", "wrong-password", IP))
                .isInstanceOf(BadCredentialsException.class)
                .hasMessage("Invalid username or password");
        verify(loginAttempts, never()).reset(anyString());
        verifyNoInteractions(adminUsers, tokens);
        assertAllPermitsFree();
    }

    @Test
    void wrongPasswordOnTheLastReservedAttemptLocksAndRecordsTheLockout() {
        when(loginAttempts.reserve("richa")).thenReturn(reservedLast());
        when(authenticationManager.authenticate(any())).thenThrow(new BadCredentialsException("Bad credentials"));
        when(adminUsers.findLockedByUsername("richa")).thenReturn(Optional.of(richa));

        assertThatThrownBy(() -> service.login("richa", "wrong-password", IP))
                .isInstanceOfSatisfying(AccountLockedException.class,
                        locked -> assertThat(locked.getRetryAfterSeconds()).isEqualTo(900));
        assertThat(richa.getFailedLoginAttempts()).isEqualTo(5);
        assertThat(richa.getLockedUntil()).isEqualTo(NOW.plus(FIFTEEN_MINUTES));
        verify(loginAttempts, never()).reset(anyString());
        verifyNoInteractions(tokens);
    }

    @Test
    void lockoutIsNotRecordedIfASuccessfulLoginHappenedAfterTheAttemptStarted() {
        when(loginAttempts.reserve("richa")).thenReturn(reservedLast());
        when(authenticationManager.authenticate(any())).thenThrow(new BadCredentialsException("Bad credentials"));
        richa.recordSuccessfulLogin(NOW.plusMillis(1));
        when(adminUsers.findLockedByUsername("richa")).thenReturn(Optional.of(richa));

        assertThatThrownBy(() -> service.login("richa", "wrong-password", IP))
                .isInstanceOf(AccountLockedException.class);
        assertThat(richa.getLockedUntil()).isNull();
        assertThat(richa.getFailedLoginAttempts()).isZero();
    }

    @Test
    void databaseErrorWhileRecordingTheLockoutStillReturnsLocked() {
        when(loginAttempts.reserve("richa")).thenReturn(reservedLast());
        when(authenticationManager.authenticate(any())).thenThrow(new BadCredentialsException("Bad credentials"));
        when(adminUsers.findLockedByUsername("richa")).thenThrow(new QueryTimeoutException("db timeout"));

        assertThatThrownBy(() -> service.login("richa", "wrong-password", IP))
                .isInstanceOf(AccountLockedException.class);
        assertAllPermitsFree();
    }

    @Test
    void lockedUsernameIsRejectedWithoutAnyPasswordCheck() {
        when(loginAttempts.reserve("richa")).thenReturn(new Reservation(5, ReservationStatus.LOCKED,
                Duration.ofMillis(61_500)));

        assertThatThrownBy(() -> service.login("richa", "correct-password", IP))
                .isInstanceOfSatisfying(AccountLockedException.class,
                        locked -> assertThat(locked.getRetryAfterSeconds()).isEqualTo(62));
        verifyNoInteractions(authenticationManager, adminUsers, tokens);
        verify(loginAttempts, never()).reset(anyString());
        assertAllPermitsFree();
    }

    @Test
    void lockedUsernameNeverReachesThePasswordEncoder() {
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        AdminLoginService realManagerService = service(new PasswordAuthenticationConfiguration()
                .adminLoginAuthenticationManager(mock(UserDetailsService.class), encoder));
        when(loginAttempts.reserve("richa")).thenReturn(new Reservation(5, ReservationStatus.LOCKED, FIFTEEN_MINUTES));

        assertThatThrownBy(() -> realManagerService.login("richa", "correct-password", IP))
                .isInstanceOf(AccountLockedException.class);
        verifyNoInteractions(encoder);
    }

    @Test
    void passwordOver72BytesIsRejectedBeforeThrottlingRedisAndBcrypt() {
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        UserDetailsService users = mock(UserDetailsService.class);
        AdminLoginService realManagerService = service(new PasswordAuthenticationConfiguration()
                .adminLoginAuthenticationManager(users, encoder));
        String tooLong = "\u20AC".repeat(25); // 25 characters, 75 bytes

        assertThatThrownBy(() -> realManagerService.login("richa", tooLong, IP))
                .isInstanceOf(PasswordPolicy.PasswordTooLongException.class)
                .hasMessageNotContaining(tooLong);
        verifyNoInteractions(encoder, users, rateLimiter, loginAttempts, adminUsers, tokens);
    }

    @Test
    void passwordOfExactly72BytesIsAccepted() {
        when(loginAttempts.reserve("richa")).thenReturn(reserved(1));
        when(adminUsers.findByUsername("richa")).thenReturn(Optional.of(richa));
        when(tokens.issue(richa)).thenReturn(issued);

        assertThat(service.login("richa", "\u20AC".repeat(24), IP)).isSameAs(issued);
    }

    @Test
    void unknownAndDisabledAccountsGetTheSameErrorAsAWrongPassword() {
        when(loginAttempts.reserve(anyString())).thenReturn(reserved(1));

        doThrow(new BadCredentialsException("Bad credentials")).when(authenticationManager).authenticate(any());
        String unknown = messageOf(() -> service.login("nobody", "whatever-password", IP));

        doThrow(new DisabledException("disabled")).when(authenticationManager).authenticate(any());
        String disabled = messageOf(() -> service.login("richa", "correct-password", IP));

        assertThat(unknown).isEqualTo(disabled).isEqualTo("Invalid username or password");
    }

    // ---- throttling and capacity ------------------------------------------------------------------------------

    @Test
    void throttledClientIpIsRejectedBeforeAnyReservationOrPasswordCheck() {
        doThrow(new LoginRateLimitedException(Duration.ofSeconds(30))).when(rateLimiter).check(IP);

        assertThatThrownBy(() -> service.login("richa", "correct-password", IP))
                .isInstanceOfSatisfying(LoginRateLimitedException.class,
                        limited -> assertThat(limited.getRetryAfterSeconds()).isEqualTo(30));
        verifyNoInteractions(loginAttempts, authenticationManager, adminUsers, tokens);
        assertAllPermitsFree();
    }

    @Test
    void noFreePasswordCheckSlotIs503WithoutReservingAnAttempt() {
        List<PasswordCheckLimiter.Permit> held = holdAllPermits();

        assertThatThrownBy(() -> service.login("richa", "correct-password", IP))
                .isInstanceOfSatisfying(LoginCapacityExceededException.class,
                        busy -> assertThat(busy.getRetryAfterSeconds()).isEqualTo(1));
        verifyNoInteractions(loginAttempts, authenticationManager);

        held.forEach(PasswordCheckLimiter.Permit::close);
        when(loginAttempts.reserve("richa")).thenReturn(reserved(1));
        when(adminUsers.findByUsername("richa")).thenReturn(Optional.of(richa));
        when(tokens.issue(richa)).thenReturn(issued);
        assertThat(service.login("richa", "correct-password", IP)).isSameAs(issued);
    }

    @Test
    void permitsAreReleasedInEveryOutcomeAndTheServiceRecovers() {
        List<Consumer<AdminLoginService>> outcomes = List.of(
                // Redis down during the reservation.
                s -> {
                    when(loginAttempts.reserve("richa"))
                            .thenThrow(new LoginUnavailableException(new QueryTimeoutException("redis")));
                    assertThatThrownBy(() -> s.login("richa", "pw-redis-down", IP))
                            .isInstanceOf(LoginUnavailableException.class);
                },
                // Database down while loading the user.
                s -> {
                    doThrow(new InternalAuthenticationServiceException("db")).when(authenticationManager)
                            .authenticate(any());
                    assertThatThrownBy(() -> s.login("richa", "pw-db-down", IP))
                            .isInstanceOf(LoginUnavailableException.class);
                },
                // Unexpected runtime error inside the password check.
                s -> {
                    doThrow(new IllegalStateException("boom")).when(authenticationManager).authenticate(any());
                    assertThatThrownBy(() -> s.login("richa", "pw-boom", IP))
                            .isInstanceOf(IllegalStateException.class);
                },
                // Token signing fails after a successful check.
                s -> {
                    doThrow(new IllegalStateException("signing")).when(tokens).issue(any());
                    assertThatThrownBy(() -> s.login("richa", "pw-sign", IP))
                            .isInstanceOf(IllegalStateException.class);
                });

        for (Consumer<AdminLoginService> outcome : outcomes) {
            for (int i = 0; i < PERMITS * 3; i++) {
                resetMocks();
                outcome.accept(service);
                assertAllPermitsFree();
            }
        }

        resetMocks();
        when(tokens.issue(richa)).thenReturn(issued);
        assertThat(service.login("richa", "correct-password", IP)).isSameAs(issued);
        assertAllPermitsFree();
    }

    // ---- infrastructure failures (fail closed, 503) -----------------------------------------------------------

    @Test
    void databaseFailureWhileLoadingTheUserIsUnavailable() {
        when(loginAttempts.reserve("richa")).thenReturn(reserved(1));
        when(authenticationManager.authenticate(any()))
                .thenThrow(new InternalAuthenticationServiceException("database down"));

        assertThatThrownBy(() -> service.login("richa", "any-password", IP))
                .isInstanceOf(LoginUnavailableException.class);
        verifyNoInteractions(tokens);
    }

    @Test
    void redisFailureDuringReservationFailsClosed() {
        when(loginAttempts.reserve("richa"))
                .thenThrow(new LoginUnavailableException(new QueryTimeoutException("Redis timeout")));

        assertThatThrownBy(() -> service.login("richa", "correct-password", IP))
                .isInstanceOf(LoginUnavailableException.class);
        verifyNoInteractions(authenticationManager, tokens);
    }

    @Test
    void redisFailureInTheIpThrottleFailsClosed() {
        doThrow(new LoginUnavailableException(new QueryTimeoutException("Redis timeout"))).when(rateLimiter).check(IP);

        assertThatThrownBy(() -> service.login("richa", "correct-password", IP))
                .isInstanceOf(LoginUnavailableException.class);
        verifyNoInteractions(loginAttempts, authenticationManager, tokens);
    }

    @Test
    void redisFailureWhileClearingTheCounterAfterSuccessIsUnavailable() {
        when(loginAttempts.reserve("richa")).thenReturn(reserved(1));
        doThrow(new LoginUnavailableException(new QueryTimeoutException("Redis timeout")))
                .when(loginAttempts).reset("richa");

        assertThatThrownBy(() -> service.login("richa", "correct-password", IP))
                .isInstanceOf(LoginUnavailableException.class);
        verifyNoInteractions(tokens);
    }

    @Test
    void databaseFailureWhileRecordingASuccessfulLoginIs503NotAServerError() {
        when(loginAttempts.reserve("richa")).thenReturn(reserved(1));
        when(adminUsers.findByUsername("richa")).thenThrow(new QueryTimeoutException("db timeout"));

        assertThatThrownBy(() -> service.login("richa", "correct-password", IP))
                .isInstanceOf(LoginUnavailableException.class);
        verifyNoInteractions(tokens);
    }

    @Test
    void transactionFailureWhileRecordingASuccessfulLoginIs503() {
        when(loginAttempts.reserve("richa")).thenReturn(reserved(1));
        when(transactionManager.getTransaction(any()))
                .thenThrow(new CannotCreateTransactionException("no connection"));

        assertThatThrownBy(() -> service.login("richa", "correct-password", IP))
                .isInstanceOf(LoginUnavailableException.class);
        verifyNoInteractions(tokens);
    }

    // ---- logging ----------------------------------------------------------------------------------------------

    @Test
    void logsIdentifyUsersByHmacNeverByRawUsername(CapturedOutput output) {
        when(loginAttempts.reserve(anyString())).thenReturn(reserved(1));
        when(adminUsers.findByUsername("richa.secret.name")).thenReturn(Optional.of(richa));
        when(tokens.issue(richa)).thenReturn(issued);
        service.login("richa.secret.name", "correct-password", IP);

        doThrow(new BadCredentialsException("Bad credentials")).when(authenticationManager).authenticate(any());
        assertThatThrownBy(() -> service.login("my-password-typed-here", "x", IP))
                .isInstanceOf(BadCredentialsException.class);

        LogIdentifiers ids = new LogIdentifiers(properties);
        assertThat(output.getAll())
                .contains(ids.forUsername("richa.secret.name"), ids.forUsername("my-password-typed-here"))
                .doesNotContain("richa.secret.name", "my-password-typed-here", IP);
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    private AdminLoginService service(AuthenticationManager manager) {
        return new AdminLoginService(manager, rateLimiter, limiter, loginAttempts, adminUsers, tokens,
                new LogIdentifiers(properties), transactionManager, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private void resetMocks() {
        org.mockito.Mockito.reset(authenticationManager, loginAttempts, adminUsers, tokens);
        when(loginAttempts.reserve("richa")).thenReturn(reserved(1));
        when(adminUsers.findByUsername("richa")).thenReturn(Optional.of(richa));
    }

    private List<PasswordCheckLimiter.Permit> holdAllPermits() {
        List<PasswordCheckLimiter.Permit> held = new java.util.ArrayList<>();
        for (int i = 0; i < PERMITS; i++) {
            held.add(limiter.acquire());
        }
        return held;
    }

    private void assertAllPermitsFree() {
        assertThat(limiter.availablePermits()).isEqualTo(PERMITS);
    }

    private static String messageOf(Runnable login) {
        try {
            login.run();
        } catch (BadCredentialsException ex) {
            return ex.getMessage();
        }
        throw new AssertionError("expected BadCredentialsException");
    }
}
