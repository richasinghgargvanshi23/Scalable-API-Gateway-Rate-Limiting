package com.richasingh.apigateway.admin.adminuser;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.admin.support.PostgresContainerConfiguration;
import com.richasingh.apigateway.admin.support.RedisContainerConfiguration;
import com.richasingh.apigateway.admin.support.SecurityTestConfiguration;
import com.richasingh.apigateway.admin.support.SecurityTestConfiguration.BootstrapCredentials;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;

/**
 * Bootstrap administrator creation at startup against PostgreSQL 18.7, with credentials supplied through the
 * test {@code EnvironmentVariables}. A fresh context is forced so its startup happens inside this class.
 */
@SpringBootTest
@Import({PostgresContainerConfiguration.class, RedisContainerConfiguration.class, SecurityTestConfiguration.class})
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
@ExtendWith(OutputCaptureExtension.class)
class BootstrapAdminIT {

    @Autowired private BootstrapCredentials bootstrap;
    @Autowired private AdminUserRepository adminUsers;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private BootstrapAdminInitializer initializer;

    @Test
    void startupCreatedExactlyOneAdministratorFromTheEnvironment() {
        assertThat(adminUsers.count()).isEqualTo(1);
        AdminUser admin = adminUsers.findByUsername(bootstrap.username()).orElseThrow();
        assertThat(admin.getRole()).isEqualTo(AdminRole.ADMIN);
        assertThat(admin.isEnabled()).isTrue();
        assertThat(admin.getPasswordHash()).isNotEqualTo(bootstrap.password()).startsWith("$2a$");
        assertThat(passwordEncoder.matches(bootstrap.password(), admin.getPasswordHash())).isTrue();
    }

    @Test
    void existingAdministratorsMeanNothingMoreIsCreated() {
        assertThat(initializer.createBootstrapAdminIfNeeded()).isFalse();
        assertThat(adminUsers.count()).isEqualTo(1);
    }

    @Test
    void startupLogsNeverContainTheBootstrapCredentials(CapturedOutput output) {
        assertThat(output.getAll())
                .contains("Bootstrap administrator created")
                .doesNotContain(bootstrap.password())
                .doesNotContain(bootstrap.username())
                .doesNotContain("Using generated security password");
    }
}
