package com.richasingh.apigateway.admin.adminuser;

import com.richasingh.apigateway.admin.shared.config.EnvironmentVariables;
import com.richasingh.apigateway.admin.shared.security.PasswordPolicy;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Creates the first administrator when {@code admin_users} is empty, so someone can log in.
 *
 * <p>Credentials come <strong>only</strong> from the operating-system environment variables
 * {@value #USERNAME_VARIABLE} and {@value #PASSWORD_VARIABLE}, never from configuration files, system
 * properties or command-line arguments. Neither value is ever logged or put in an exception message.
 *
 * <ul>
 *   <li>Table empty, both variables valid: create one {@code ADMIN} with a BCrypt hash.</li>
 *   <li>Table empty, a variable missing or invalid: <strong>startup fails</strong> with a message naming
 *       the variable and the rule (not the value).</li>
 *   <li>Table not empty: nothing is created; the variables are ignored.</li>
 * </ul>
 *
 * <p>Runs after all singletons exist (Flyway has migrated) and before the web server starts accepting
 * requests, so a failure stops the service before it serves anything.
 */
@Component
public class BootstrapAdminInitializer implements SmartInitializingSingleton {

    public static final String USERNAME_VARIABLE = "BOOTSTRAP_ADMIN_USERNAME";
    public static final String PASSWORD_VARIABLE = "BOOTSTRAP_ADMIN_PASSWORD";

    private static final Logger log = LoggerFactory.getLogger(BootstrapAdminInitializer.class);

    private final AdminUserRepository adminUsers;
    private final PasswordEncoder passwordEncoder;
    private final EnvironmentVariables environment;
    private final TransactionTemplate transactions;

    public BootstrapAdminInitializer(AdminUserRepository adminUsers, PasswordEncoder passwordEncoder,
            EnvironmentVariables environment, PlatformTransactionManager transactionManager) {
        this.adminUsers = adminUsers;
        this.passwordEncoder = passwordEncoder;
        this.environment = environment;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Override
    public void afterSingletonsInstantiated() {
        createBootstrapAdminIfNeeded();
    }

    /**
     * @return true if an administrator was created by this call
     * @throws IllegalStateException if the table is empty and the bootstrap variables are missing or invalid
     */
    public boolean createBootstrapAdminIfNeeded() {
        Optional<String> username = nonBlank(USERNAME_VARIABLE);
        Optional<String> password = nonBlank(PASSWORD_VARIABLE);

        if (adminUsers.count() > 0) {
            if (username.isPresent() || password.isPresent()) {
                log.warn("Administrators already exist, so {} and {} are ignored. Remove them from the environment.",
                        USERNAME_VARIABLE, PASSWORD_VARIABLE);
            }
            return false;
        }

        List<String> missing = new ArrayList<>();
        if (username.isEmpty()) {
            missing.add(USERNAME_VARIABLE);
        }
        if (password.isEmpty()) {
            missing.add(PASSWORD_VARIABLE);
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException("No administrator exists and the bootstrap credentials are missing: set "
                    + String.join(" and ", missing) + " as environment variables to create the first administrator."
                    + " These values are read only from the operating-system environment.");
        }

        String normalizedUsername = AdminUser.normalizeUsername(username.get());
        if (!normalizedUsername.matches(AdminUser.USERNAME_PATTERN)) {
            throw new IllegalStateException(USERNAME_VARIABLE + " is invalid: after lower-casing it must match "
                    + AdminUser.USERNAME_PATTERN);
        }
        try {
            PasswordPolicy.requireValidNewPassword(password.get(), PASSWORD_VARIABLE);
        } catch (IllegalArgumentException ex) {
            // The policy message names the variable and the rule, never the value.
            throw new IllegalStateException(ex.getMessage());
        }

        String passwordHash = passwordEncoder.encode(password.get());
        try {
            transactions.executeWithoutResult(status ->
                    adminUsers.saveAndFlush(new AdminUser(normalizedUsername, passwordHash, AdminRole.ADMIN)));
        } catch (DataIntegrityViolationException ex) {
            // Another instance starting at the same time created it first (unique username constraint).
            log.info("Bootstrap administrator was already created by another instance");
            return false;
        }
        log.info("Bootstrap administrator created");
        return true;
    }

    private Optional<String> nonBlank(String variable) {
        return environment.get(variable).filter(value -> !value.isBlank());
    }
}
