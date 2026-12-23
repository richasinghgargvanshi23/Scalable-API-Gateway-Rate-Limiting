package com.richasingh.apigateway.admin.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.richasingh.apigateway.admin.adminuser.AdminRole;
import com.richasingh.apigateway.admin.adminuser.AdminUser;
import com.richasingh.apigateway.admin.auth.JwtTokenService;
import com.richasingh.apigateway.admin.security.AdminSecurityProperties;
import com.richasingh.apigateway.admin.security.JwtConfiguration;
import com.richasingh.apigateway.admin.security.SecurityConfiguration;
import com.richasingh.apigateway.admin.shared.time.ClockConfiguration;
import com.richasingh.apigateway.admin.shared.web.ResourceNotFoundException;
import com.richasingh.apigateway.admin.support.TestSecrets;
import java.time.Clock;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/** Web layer of the analytics API: error mapping and parameter validation, with the service mocked. */
@WebMvcTest(controllers = AnalyticsController.class)
@Import({SecurityConfiguration.class, JwtConfiguration.class, ClockConfiguration.class, AnalyticsConfiguration.class})
class AnalyticsWebMvcTest {

    private static final String JWT_SECRET = TestSecrets.jwtSecret();

    @DynamicPropertySource
    static void securityProperties(DynamicPropertyRegistry registry) {
        registry.add("admin.security.jwt.secret", () -> JWT_SECRET);
    }

    @Autowired private MockMvc mvc;
    @Autowired private JwtEncoder encoder;
    @Autowired private AdminSecurityProperties properties;

    @MockitoBean
    private AnalyticsService analytics;

    @Test
    void aQueryTimeoutBecomesAGeneric503WithoutDatabaseDetails() throws Exception {
        when(analytics.overview(any())).thenThrow(new QueryTimeoutException(
                "PreparedStatementCallback; SQL [SELECT count(*) FROM request_logs r WHERE ...]; ERROR: canceling "
                        + "statement due to user request"));

        MvcResult result = mvc.perform(get("/api/v1/analytics/overview").header("Authorization", bearer()))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.detail").value("The service is temporarily unavailable. Try again later."))
                .andReturn();
        assertThat(result.getResponse().getContentAsString()).doesNotContain("SQL").doesNotContain("request_logs")
                .doesNotContain("canceling");
    }

    @Test
    void anUnknownClientIs404() throws Exception {
        UUID id = UUID.randomUUID();
        when(analytics.client(eq(id), any())).thenThrow(new ResourceNotFoundException("Client"));

        mvc.perform(get("/api/v1/analytics/clients/" + id).header("Authorization", bearer()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("Client not found"));
    }

    @Test
    void invalidParametersNeverReachTheService() throws Exception {
        for (String path : new String[] {"/api/v1/analytics/overview?from=2026-13-01T00:00:00Z",
                "/api/v1/analytics/overview?to=1700000000", "/api/v1/analytics/overview?interval=minute",
                "/api/v1/analytics/requests?size=1000", "/api/v1/analytics/requests?outcome=success",
                "/api/v1/analytics/errors?clientId=abc", "/api/v1/analytics/services/123"}) {
            mvc.perform(get(path).header("Authorization", bearer()))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.status").value(400));
        }
        verifyNoInteractions(analytics);
    }

    @Test
    void theRangeIsValidatedBeforeTheService() throws Exception {
        mvc.perform(get("/api/v1/analytics/overview?from=2026-01-01T00:00:00Z&to=2025-01-01T00:00:00Z")
                        .header("Authorization", bearer()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("from"));
        mvc.perform(get("/api/v1/analytics/errors?from=2020-01-01T00:00:00Z&to=2020-03-01T00:00:00Z")
                        .header("Authorization", bearer()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("to"));
        verifyNoInteractions(analytics);
    }

    private String bearer() {
        AdminUser viewer = new AdminUser("viewer", "$2a$04$hash", AdminRole.VIEWER);
        ReflectionTestUtils.setField(viewer, "id", UUID.randomUUID());
        return "Bearer " + new JwtTokenService(encoder, properties, Clock.systemUTC()).issue(viewer).value();
    }
}
