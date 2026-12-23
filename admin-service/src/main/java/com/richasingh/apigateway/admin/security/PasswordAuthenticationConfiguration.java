package com.richasingh.apigateway.admin.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * Username/password verification used by the login endpoint.
 *
 * <ul>
 *   <li>{@link DaoAuthenticationProvider} hides "user not found" as bad credentials and, for unknown users,
 *       still runs a BCrypt comparison against a dummy hash, so response times do not reveal which
 *       usernames exist.</li>
 *   <li>The password is always checked <em>before</em> the account's enabled flag, so a disabled account
 *       also costs one BCrypt comparison and is reported with the same generic error.</li>
 *   <li>Defining these beans (with {@code AdminUserDetailsService}) stops Spring Boot from creating its
 *       default in-memory user with a generated password.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class PasswordAuthenticationConfiguration {

    @Bean
    public PasswordEncoder passwordEncoder(AdminSecurityProperties properties) {
        return new BCryptPasswordEncoder(properties.passwordHash().bcryptStrength());
    }

    @Bean
    public AuthenticationManager adminLoginAuthenticationManager(UserDetailsService userDetailsService,
            PasswordEncoder passwordEncoder) {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider(userDetailsService);
        provider.setPasswordEncoder(passwordEncoder);
        provider.setPreAuthenticationChecks(user -> {
            // Nothing before the password check (see class comment). Lockout is enforced in Redis.
        });
        provider.setPostAuthenticationChecks(user -> {
            if (!user.isEnabled()) {
                throw new DisabledException("Administrator account is disabled");
            }
        });
        return new ProviderManager(provider);
    }
}
