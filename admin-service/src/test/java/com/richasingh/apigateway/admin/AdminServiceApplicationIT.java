package com.richasingh.apigateway.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.admin.security.AdminUserDetailsService;
import com.richasingh.apigateway.admin.support.PostgresContainerConfiguration;
import com.richasingh.apigateway.admin.support.RedisContainerConfiguration;
import com.richasingh.apigateway.admin.support.SecurityTestConfiguration;
import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;

/**
 * Full application context against real PostgreSQL 18 and Redis: migrations apply, Hibernate validates the
 * entities against the migrated schema, the connection pool is configured, and Redis is reachable.
 *
 * <p>Since Phase 4 the context also needs a JWT secret and bootstrap administrator credentials; both are
 * generated at runtime by {@link SecurityTestConfiguration}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresContainerConfiguration.class, RedisContainerConfiguration.class, SecurityTestConfiguration.class})
class AdminServiceApplicationIT {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private Flyway flyway;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private ApplicationContext context;

    @Test
    void jdbcConnectionReachesPostgres18() {
        Integer majorVersion = jdbcTemplate.queryForObject(
                "SELECT current_setting('server_version_num')::int / 10000", Integer.class);

        assertThat(majorVersion).isEqualTo(18);
    }

    @Test
    void allMigrationsAreApplied() {
        assertThat(flyway.info().applied())
                .extracting(info -> info.getVersion().getVersion())
                .containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9");
        assertThat(flyway.info().pending()).isEmpty();
    }

    @Test
    void dataSourceIsTheConfiguredHikariPool() {
        assertThat(dataSource).isInstanceOf(HikariDataSource.class);
        HikariDataSource hikari = (HikariDataSource) dataSource;
        assertThat(hikari.getPoolName()).isEqualTo("admin-service-db-pool");
        assertThat(hikari.getMaximumPoolSize()).isEqualTo(10);
        assertThat(hikari.getConnectionTimeout()).isEqualTo(5_000);
    }

    @Test
    void redisConnectionReachesRedis() {
        String reply = redisTemplate.execute(connection -> connection.ping(), true);

        assertThat(reply).isEqualToIgnoringCase("PONG");
    }

    @Test
    void adminUsersAreTheOnlyUserStoreSoNoDefaultPasswordIsGenerated() {
        assertThat(context.getBean(UserDetailsService.class)).isInstanceOf(AdminUserDetailsService.class);
        assertThat(context.getBeansOfType(InMemoryUserDetailsManager.class)).isEmpty();
    }
}
