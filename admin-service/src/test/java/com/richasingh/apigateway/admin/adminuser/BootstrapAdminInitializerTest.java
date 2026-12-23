package com.richasingh.apigateway.admin.adminuser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.richasingh.apigateway.admin.support.TestSecrets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Bootstrap rules with a mocked repository and a fake environment (the real process environment is never read).
 */
class BootstrapAdminInitializerTest {

    private static final String USERNAME_VARIABLE = BootstrapAdminInitializer.USERNAME_VARIABLE;
    private static final String PASSWORD_VARIABLE = BootstrapAdminInitializer.PASSWORD_VARIABLE;

    private final AdminUserRepository adminUsers = mock(AdminUserRepository.class);
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
    private final Map<String, String> environment = new HashMap<>();
    private final BootstrapAdminInitializer initializer = new BootstrapAdminInitializer(adminUsers, encoder,
            name -> Optional.ofNullable(environment.get(name)), mock(PlatformTransactionManager.class));

    @Test
    void emptyTableWithValidVariablesCreatesOneAdmin() {
        String password = TestSecrets.password();
        environment.put(USERNAME_VARIABLE, "  Richa.Admin ");
        environment.put(PASSWORD_VARIABLE, password);

        assertThat(initializer.createBootstrapAdminIfNeeded()).isTrue();

        ArgumentCaptor<AdminUser> saved = ArgumentCaptor.forClass(AdminUser.class);
        verify(adminUsers).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getUsername()).isEqualTo("richa.admin");
        assertThat(saved.getValue().getRole()).isEqualTo(AdminRole.ADMIN);
        assertThat(saved.getValue().getPasswordHash()).isNotEqualTo(password).startsWith("$2a$04$");
        assertThat(encoder.matches(password, saved.getValue().getPasswordHash())).isTrue();
    }

    @Test
    void emptyTableWithoutUsernameFailsAndNamesOnlyTheMissingVariable() {
        String password = TestSecrets.password();
        environment.put(PASSWORD_VARIABLE, password);

        assertThatIllegalStateException().isThrownBy(initializer::createBootstrapAdminIfNeeded)
                .withMessageContaining(USERNAME_VARIABLE)
                .withMessageNotContaining("set " + PASSWORD_VARIABLE)
                .withMessageNotContaining(password);
        verify(adminUsers, never()).saveAndFlush(any());
    }

    @Test
    void emptyTableWithoutPasswordFails() {
        environment.put(USERNAME_VARIABLE, "richa");

        assertThatIllegalStateException().isThrownBy(initializer::createBootstrapAdminIfNeeded)
                .withMessageContaining(PASSWORD_VARIABLE)
                .withMessageNotContaining("richa");
    }

    @Test
    void emptyTableWithNoVariablesNamesBoth() {
        assertThatIllegalStateException().isThrownBy(initializer::createBootstrapAdminIfNeeded)
                .withMessageContaining(USERNAME_VARIABLE + " and " + PASSWORD_VARIABLE);
    }

    @Test
    void blankValuesCountAsMissing() {
        environment.put(USERNAME_VARIABLE, "   ");
        environment.put(PASSWORD_VARIABLE, "");

        assertThatIllegalStateException().isThrownBy(initializer::createBootstrapAdminIfNeeded)
                .withMessageContaining(USERNAME_VARIABLE + " and " + PASSWORD_VARIABLE);
    }

    @Test
    void invalidUsernameFailsWithoutEchoingIt() {
        environment.put(USERNAME_VARIABLE, "bad name!");
        environment.put(PASSWORD_VARIABLE, TestSecrets.password());

        assertThatIllegalStateException().isThrownBy(initializer::createBootstrapAdminIfNeeded)
                .withMessageContaining(USERNAME_VARIABLE + " is invalid")
                .withMessageNotContaining("bad name!");
    }

    @Test
    void passwordShorterThan12CharactersFailsWithoutEchoingIt() {
        environment.put(USERNAME_VARIABLE, "richa");
        environment.put(PASSWORD_VARIABLE, "short-pw-11");

        assertThatIllegalStateException().isThrownBy(initializer::createBootstrapAdminIfNeeded)
                .withMessage(PASSWORD_VARIABLE + " must be at least 12 characters long");
    }

    @Test
    void passwordOver72BytesFailsEvenWhenItHasFewCharacters() {
        String password = "\u20AC".repeat(25); // 25 characters, 75 bytes
        environment.put(USERNAME_VARIABLE, "richa");
        environment.put(PASSWORD_VARIABLE, password);

        assertThatIllegalStateException().isThrownBy(initializer::createBootstrapAdminIfNeeded)
                .withMessage(PASSWORD_VARIABLE + " must be at most 72 bytes in UTF-8");
        verify(adminUsers, never()).saveAndFlush(any());
    }

    @Test
    void existingAdministratorsMeanNothingIsCreatedEvenWithoutVariables() {
        when(adminUsers.count()).thenReturn(1L);

        assertThat(initializer.createBootstrapAdminIfNeeded()).isFalse();
        verify(adminUsers, never()).saveAndFlush(any());
    }

    @Test
    void existingAdministratorsMeanTheVariablesAreIgnored() {
        when(adminUsers.count()).thenReturn(2L);
        environment.put(USERNAME_VARIABLE, "richa");
        environment.put(PASSWORD_VARIABLE, TestSecrets.password());

        assertThat(initializer.createBootstrapAdminIfNeeded()).isFalse();
        verify(adminUsers, never()).saveAndFlush(any());
    }

    @Test
    void concurrentCreationByAnotherInstanceIsNotAnError() {
        environment.put(USERNAME_VARIABLE, "richa");
        environment.put(PASSWORD_VARIABLE, TestSecrets.password());
        when(adminUsers.saveAndFlush(any())).thenThrow(new DataIntegrityViolationException("uk_admin_users_username"));

        assertThat(initializer.createBootstrapAdminIfNeeded()).isFalse();
    }
}
