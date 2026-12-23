package com.richasingh.apigateway.admin.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.richasingh.apigateway.admin.support.TestSecurityProperties;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * The login {@link AuthenticationManager}: real BCrypt (strength 4) with a mocked user store.
 */
class PasswordAuthenticationConfigurationTest {

    private static final String PASSWORD = "correct-horse-battery";

    private final PasswordEncoder encoder = spy(new BCryptPasswordEncoder(4));
    private final String hash = new BCryptPasswordEncoder(4).encode(PASSWORD);
    private final UserDetailsService users = mock(UserDetailsService.class);
    private final AuthenticationManager manager =
            new PasswordAuthenticationConfiguration().adminLoginAuthenticationManager(users, encoder);

    @Test
    void correctPasswordAuthenticatesWithTheRole() {
        when(users.loadUserByUsername("richa")).thenReturn(user(true));

        Authentication result = manager.authenticate(token("richa", PASSWORD));

        assertThat(result.isAuthenticated()).isTrue();
        // Spring Security 7 also adds FACTOR_PASSWORD, recording how the user authenticated.
        assertThat(result.getAuthorities()).extracting(GrantedAuthority::getAuthority)
                .containsExactlyInAnyOrder("ROLE_ADMIN", "FACTOR_PASSWORD");
    }

    @Test
    void wrongPasswordIsBadCredentials() {
        when(users.loadUserByUsername("richa")).thenReturn(user(true));

        assertThatThrownBy(() -> manager.authenticate(token("richa", "wrong-password")))
                .isInstanceOf(BadCredentialsException.class);
    }

    @Test
    void unknownUserIsBadCredentialsAndStillRunsBcrypt() {
        when(users.loadUserByUsername("nobody")).thenThrow(new UsernameNotFoundException("Unknown administrator"));

        assertThatThrownBy(() -> manager.authenticate(token("nobody", PASSWORD)))
                .isExactlyInstanceOf(BadCredentialsException.class);
        // Timing-attack protection: a dummy BCrypt comparison is made even though the user does not exist.
        verify(encoder, atLeastOnce()).matches(anyString(), anyString());
    }

    @Test
    void disabledAccountWithWrongPasswordIsBadCredentials() {
        when(users.loadUserByUsername("richa")).thenReturn(user(false));

        assertThatThrownBy(() -> manager.authenticate(token("richa", "wrong-password")))
                .isExactlyInstanceOf(BadCredentialsException.class);
    }

    @Test
    void disabledAccountIsCheckedOnlyAfterThePassword() {
        when(users.loadUserByUsername("richa")).thenReturn(user(false));

        assertThatThrownBy(() -> manager.authenticate(token("richa", PASSWORD)))
                .isInstanceOf(DisabledException.class);
        verify(encoder).matches(PASSWORD, hash);
    }

    @Test
    void passwordEncoderUsesTheConfiguredStrength() {
        AdminSecurityProperties defaults = TestSecurityProperties.defaults().build();
        AdminSecurityProperties properties = new AdminSecurityProperties(defaults.jwt(), defaults.lockout(),
                new AdminSecurityProperties.PasswordHash(5), defaults.login());

        String encoded = new PasswordAuthenticationConfiguration().passwordEncoder(properties).encode(PASSWORD);

        assertThat(encoded).startsWith("$2a$05$");
    }

    private User user(boolean enabled) {
        return (User) User.withUsername("richa").password(hash).roles("ADMIN").disabled(!enabled).build();
    }

    private static UsernamePasswordAuthenticationToken token(String username, String password) {
        return UsernamePasswordAuthenticationToken.unauthenticated(username, password);
    }
}
