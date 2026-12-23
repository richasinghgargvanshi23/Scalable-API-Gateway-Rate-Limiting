package com.richasingh.apigateway.admin.management;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.richasingh.apigateway.admin.access.AccessGrantController;
import com.richasingh.apigateway.admin.access.AccessGrantResponse;
import com.richasingh.apigateway.admin.access.AccessGrantService;
import com.richasingh.apigateway.admin.adminuser.AdminRole;
import com.richasingh.apigateway.admin.adminuser.AdminUser;
import com.richasingh.apigateway.admin.apikey.ApiKeyController;
import com.richasingh.apigateway.admin.apikey.ApiKeyManagementService;
import com.richasingh.apigateway.admin.apikey.ApiKeyResponse;
import com.richasingh.apigateway.admin.apikey.CreatedApiKeyResponse;
import com.richasingh.apigateway.admin.auth.JwtTokenService;
import com.richasingh.apigateway.admin.backendservice.BackendServiceController;
import com.richasingh.apigateway.admin.backendservice.BackendServiceManagementService;
import com.richasingh.apigateway.admin.backendservice.BackendServiceResponse;
import com.richasingh.apigateway.admin.client.ClientController;
import com.richasingh.apigateway.admin.client.ClientManagementService;
import com.richasingh.apigateway.admin.client.ClientResponse;
import com.richasingh.apigateway.admin.ratelimit.RateLimitController;
import com.richasingh.apigateway.admin.ratelimit.RateLimitManagementService;
import com.richasingh.apigateway.admin.ratelimit.RateLimitResponse;
import com.richasingh.apigateway.admin.security.AdminSecurityProperties;
import com.richasingh.apigateway.admin.security.JwtConfiguration;
import com.richasingh.apigateway.admin.security.SecurityConfiguration;
import com.richasingh.apigateway.admin.shared.time.ClockConfiguration;
import com.richasingh.apigateway.admin.shared.web.ConflictException;
import com.richasingh.apigateway.admin.shared.web.FieldErrorException;
import com.richasingh.apigateway.admin.shared.web.ManagementApi;
import com.richasingh.apigateway.admin.shared.web.PageResponse;
import com.richasingh.apigateway.admin.shared.web.ResourceNotFoundException;
import com.richasingh.apigateway.admin.support.TestSecrets;
import com.richasingh.apigateway.common.model.ApiKeyStatus;
import com.richasingh.apigateway.common.model.ClientStatus;
import com.richasingh.apigateway.common.model.RateLimitBounds;
import com.richasingh.apigateway.common.model.RateLimitFailMode;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import tools.jackson.databind.json.JsonMapper;

/**
 * Web layer of the management API with the real security configuration and real JWT validation; services are
 * mocked. Covers the role matrix for every endpoint, request validation and the problem-detail error mapping.
 */
@WebMvcTest(controllers = {ClientController.class, ApiKeyController.class, BackendServiceController.class,
        AccessGrantController.class, RateLimitController.class})
@Import({SecurityConfiguration.class, JwtConfiguration.class, ClockConfiguration.class})
class ManagementApiWebMvcTest {

    private static final String JWT_SECRET = TestSecrets.jwtSecret();
    private static final UUID ID = UUID.randomUUID();
    private static final UUID OTHER_ID = UUID.randomUUID();
    private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.SECONDS);

    @DynamicPropertySource
    static void securityProperties(DynamicPropertyRegistry registry) {
        registry.add("admin.security.jwt.secret", () -> JWT_SECRET);
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JsonMapper json;

    @Autowired
    private JwtEncoder encoder;

    @Autowired
    private AdminSecurityProperties properties;

    @MockitoBean
    private ClientManagementService clients;

    @MockitoBean
    private ApiKeyManagementService apiKeys;

    @MockitoBean
    private BackendServiceManagementService backendServices;

    @MockitoBean
    private AccessGrantService accessGrants;

    @MockitoBean
    private RateLimitManagementService rateLimits;

    @BeforeEach
    void stubServices() {
        ClientResponse client = new ClientResponse(ID, "Acme", null, null, ClientStatus.ACTIVE, null, 0, NOW, NOW);
        when(clients.create(any(), any())).thenReturn(client);
        when(clients.get(any())).thenReturn(client);
        when(clients.update(any(), any())).thenReturn(client);
        when(clients.suspend(any())).thenReturn(client);
        when(clients.activate(any())).thenReturn(client);
        when(clients.list(any(), anyInt(), anyInt())).thenReturn(new PageResponse<>(List.of(client), 0, 20, 1, 1));

        ApiKeyResponse key = new ApiKeyResponse(OTHER_ID, ID, "ci", "agw_abcdefgh", ApiKeyStatus.ACTIVE, null, null,
                null, NOW);
        when(apiKeys.create(any(), any())).thenReturn(new CreatedApiKeyResponse(OTHER_ID, ID, "ci", "agw_abcdefgh",
                ApiKeyStatus.ACTIVE, null, NOW, "agw_" + "x".repeat(43)));
        when(apiKeys.get(any(), any())).thenReturn(key);
        when(apiKeys.list(any())).thenReturn(List.of(key));
        when(apiKeys.revoke(any(), any())).thenReturn(key);

        BackendServiceResponse service = new BackendServiceResponse(ID, "Orders", "orders", "/api/orders",
                "https://203.0.113.10", 0, 2000, 5000, true, RateLimitFailMode.OPEN, true, 0, NOW, NOW);
        when(backendServices.create(any())).thenReturn(service);
        when(backendServices.get(any())).thenReturn(service);
        when(backendServices.update(any(), any())).thenReturn(service);
        when(backendServices.list(anyInt(), anyInt())).thenReturn(new PageResponse<>(List.of(service), 0, 20, 1, 1));

        AccessGrantResponse grant = new AccessGrantResponse(ID, OTHER_ID, NOW, null);
        when(accessGrants.grant(any(), any(), any())).thenReturn(grant);
        when(accessGrants.get(any(), any())).thenReturn(grant);
        when(accessGrants.listForClient(any())).thenReturn(List.of(grant));
        when(accessGrants.listForService(any())).thenReturn(List.of(grant));

        RateLimitResponse policy = new RateLimitResponse(ID, ID, null, 10, 5, 1, true, 0, NOW, NOW);
        when(rateLimits.create(any())).thenReturn(policy);
        when(rateLimits.get(any())).thenReturn(policy);
        when(rateLimits.update(any(), any())).thenReturn(policy);
        when(rateLimits.list(any(), any(), anyInt(), anyInt()))
                .thenReturn(new PageResponse<>(List.of(policy), 0, 20, 1, 1));
    }

    // ---------------------------------------------------------------- role matrix

    static Stream<Arguments> reads() {
        return Stream.of(
                Arguments.of("/api/v1/clients"),
                Arguments.of("/api/v1/clients/" + ID),
                Arguments.of("/api/v1/clients/" + ID + "/api-keys"),
                Arguments.of("/api/v1/clients/" + ID + "/api-keys/" + OTHER_ID),
                Arguments.of("/api/v1/clients/" + ID + "/access"),
                Arguments.of("/api/v1/clients/" + ID + "/access/" + OTHER_ID),
                Arguments.of("/api/v1/backend-services"),
                Arguments.of("/api/v1/backend-services/" + ID),
                Arguments.of("/api/v1/backend-services/" + ID + "/access"),
                Arguments.of("/api/v1/rate-limits"),
                Arguments.of("/api/v1/rate-limits/" + ID));
    }

    static Stream<Arguments> writes() {
        Map<String, Object> client = Map.of("name", "Acme");
        Map<String, Object> clientUpdate = Map.of("name", "Acme", "version", 0);
        Map<String, Object> service = Map.of("name", "Orders", "routeId", "orders", "pathPrefix", "/api/orders",
                "targetUri", "https://203.0.113.10");
        Map<String, Object> serviceUpdate = new LinkedHashMap<>(service);
        serviceUpdate.remove("routeId");
        serviceUpdate.putAll(Map.of("stripPrefix", 0, "connectTimeoutMs", 2000, "responseTimeoutMs", 5000,
                "retryEnabled", true, "rateLimitFailMode", "OPEN", "enabled", true, "version", 0));
        Map<String, Object> policy = Map.of("clientId", ID, "burstCapacity", 10, "replenishTokens", 5,
                "replenishPeriodSeconds", 1);
        Map<String, Object> policyUpdate = Map.of("burstCapacity", 10, "replenishTokens", 5,
                "replenishPeriodSeconds", 1, "enabled", true, "version", 0);
        return Stream.of(
                Arguments.of("POST", "/api/v1/clients", client, 201),
                Arguments.of("PUT", "/api/v1/clients/" + ID, clientUpdate, 200),
                Arguments.of("POST", "/api/v1/clients/" + ID + "/suspend", null, 200),
                Arguments.of("POST", "/api/v1/clients/" + ID + "/activate", null, 200),
                Arguments.of("DELETE", "/api/v1/clients/" + ID, null, 204),
                Arguments.of("POST", "/api/v1/clients/" + ID + "/api-keys", Map.of("name", "ci"), 201),
                Arguments.of("POST", "/api/v1/clients/" + ID + "/api-keys/" + OTHER_ID + "/revoke", null, 200),
                Arguments.of("POST", "/api/v1/clients/" + ID + "/access", Map.of("serviceId", OTHER_ID), 201),
                Arguments.of("DELETE", "/api/v1/clients/" + ID + "/access/" + OTHER_ID, null, 204),
                Arguments.of("POST", "/api/v1/backend-services", service, 201),
                Arguments.of("PUT", "/api/v1/backend-services/" + ID, serviceUpdate, 200),
                Arguments.of("DELETE", "/api/v1/backend-services/" + ID, null, 204),
                Arguments.of("POST", "/api/v1/rate-limits", policy, 201),
                Arguments.of("PUT", "/api/v1/rate-limits/" + ID, policyUpdate, 200),
                Arguments.of("DELETE", "/api/v1/rate-limits/" + ID, null, 204));
    }

    @ParameterizedTest(name = "GET {0}")
    @MethodSource("reads")
    void readsNeedATokenAndAreAllowedForBothRoles(String path) throws Exception {
        mvc.perform(get(path)).andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        mvc.perform(get(path).header("Authorization", bearer(AdminRole.VIEWER))).andExpect(status().isOk());
        mvc.perform(get(path).header("Authorization", bearer(AdminRole.ADMIN))).andExpect(status().isOk());
        mvc.perform(get(path).header("Authorization", "Bearer " + tokenWithRoles(List.of())))
                .andExpect(status().isForbidden());
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("writes")
    void writesAreForAdminsOnly(String method, String path, Object body, int adminStatus) throws Exception {
        mvc.perform(write(method, path, body)).andExpect(status().isUnauthorized());
        mvc.perform(write(method, path, body).header("Authorization", "Bearer not-a-jwt"))
                .andExpect(status().isUnauthorized());
        mvc.perform(write(method, path, body).header("Authorization", "Bearer " + tokenWithRoles(List.of())))
                .andExpect(status().isForbidden());
        mvc.perform(write(method, path, body).header("Authorization", "Bearer " + tokenWithRoles(List.of("AUDITOR"))))
                .andExpect(status().isForbidden());
        mvc.perform(write(method, path, body).header("Authorization", bearer(AdminRole.VIEWER)))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(403));
        verifyNoInteractions(clients, apiKeys, backendServices, accessGrants, rateLimits);

        mvc.perform(write(method, path, body).header("Authorization", bearer(AdminRole.ADMIN)))
                .andExpect(status().is(adminStatus));
    }

    /**
     * Defence in depth: besides the URL rules in {@link SecurityConfiguration}, every management controller allows
     * reads to both roles at class level, and every non-GET handler repeats {@code hasRole('ADMIN')}.
     */
    @Test
    void everyWriteHandlerIsAnnotatedAdminOnly() {
        List<Class<?>> controllers = List.of(ClientController.class, ApiKeyController.class,
                BackendServiceController.class, AccessGrantController.class, RateLimitController.class);
        List<String> missing = new ArrayList<>();
        for (Class<?> controller : controllers) {
            assertThat(controller.isAnnotationPresent(ManagementApi.class)).as(controller.getSimpleName()).isTrue();
            assertThat(controller.getAnnotation(PreAuthorize.class).value())
                    .as(controller.getSimpleName()).isEqualTo("hasAnyRole('ADMIN', 'VIEWER')");
            for (Method method : controller.getDeclaredMethods()) {
                boolean mapped = Arrays.stream(method.getAnnotations()).anyMatch(annotation ->
                        annotation.annotationType().isAnnotationPresent(RequestMapping.class));
                if (!mapped || method.isAnnotationPresent(GetMapping.class)) {
                    continue;
                }
                PreAuthorize rule = method.getAnnotation(PreAuthorize.class);
                if (rule == null || !rule.value().equals("hasRole('ADMIN')")) {
                    missing.add(controller.getSimpleName() + "." + method.getName());
                }
            }
        }
        assertThat(missing).isEmpty();
    }

    // ---------------------------------------------------------------- responses

    @Test
    void createReturnsARelativeLocation() throws Exception {
        mvc.perform(write("POST", "/api/v1/clients", Map.of("name", "Acme"))
                        .header("Authorization", bearer(AdminRole.ADMIN))
                        .header("Host", "attacker.example"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/v1/clients/" + ID));
    }

    @Test
    void theOneResponseWithAnApiKeyMustNotBeCached() throws Exception {
        mvc.perform(write("POST", "/api/v1/clients/" + ID + "/api-keys", Map.of("name", "ci"))
                        .header("Authorization", bearer(AdminRole.ADMIN)))
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Location", "/api/v1/clients/" + ID + "/api-keys/" + OTHER_ID))
                .andExpect(jsonPath("$.apiKey").isNotEmpty());
    }

    @Test
    void keyReadsNeverContainTheKeyOrItsHash() throws Exception {
        MvcResult result = mvc.perform(get("/api/v1/clients/" + ID + "/api-keys")
                        .header("Authorization", bearer(AdminRole.VIEWER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].keyPrefix").value("agw_abcdefgh"))
                .andReturn();

        assertThat(result.getResponse().getContentAsString()).doesNotContain("apiKey\"", "keyHash", "hash");
    }

    // ---------------------------------------------------------------- validation

    @Test
    void invalidClientFieldsAreReportedPerField() throws Exception {
        mvc.perform(write("POST", "/api/v1/clients", Map.of("name", " ", "contactEmail", "not-an-email"))
                        .header("Authorization", bearer(AdminRole.ADMIN)))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Request validation failed"))
                .andExpect(jsonPath("$.errors[?(@.field == 'name')]").exists())
                .andExpect(jsonPath("$.errors[?(@.field == 'contactEmail')]").exists());
        verifyNoInteractions(clients);
    }

    @Test
    void updatesRequireTheVersion() throws Exception {
        mvc.perform(write("PUT", "/api/v1/clients/" + ID, Map.of("name", "Acme"))
                        .header("Authorization", bearer(AdminRole.ADMIN)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("version"));
    }

    @Test
    void rateLimitBoundsAreEnforced() throws Exception {
        Map<String, Object> tooBig = Map.of("clientId", ID, "burstCapacity", RateLimitBounds.MAX_BURST_CAPACITY + 1,
                "replenishTokens", 0, "replenishPeriodSeconds", RateLimitBounds.MAX_REPLENISH_PERIOD_SECONDS + 1);

        mvc.perform(write("POST", "/api/v1/rate-limits", tooBig).header("Authorization", bearer(AdminRole.ADMIN)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.length()").value(3));
        verifyNoInteractions(rateLimits);
    }

    @Test
    void routeIdAndPathPrefixMustMatchTheirPatterns() throws Exception {
        Map<String, Object> body = Map.of("name", "Orders", "routeId", "Orders Route", "pathPrefix", "api/orders",
                "targetUri", "https://203.0.113.10");

        mvc.perform(write("POST", "/api/v1/backend-services", body).header("Authorization", bearer(AdminRole.ADMIN)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[?(@.field == 'routeId')]").exists())
                .andExpect(jsonPath("$.errors[?(@.field == 'pathPrefix')]").exists());
        verifyNoInteractions(backendServices);
    }

    @Test
    void pageParametersAreBounded() throws Exception {
        mvc.perform(get("/api/v1/clients?size=101").header("Authorization", bearer(AdminRole.VIEWER)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("size"));
        mvc.perform(get("/api/v1/rate-limits?page=-1").header("Authorization", bearer(AdminRole.VIEWER)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("page"));
        mvc.perform(get("/api/v1/backend-services?size=0").header("Authorization", bearer(AdminRole.VIEWER)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void malformedPathAndQueryValuesAreNotEchoed() throws Exception {
        MvcResult badId = mvc.perform(get("/api/v1/clients/<script>x").header("Authorization",
                        bearer(AdminRole.VIEWER)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("clientId"))
                .andExpect(jsonPath("$.errors[0].message").value("has an invalid value"))
                .andReturn();
        assertThat(badId.getResponse().getContentAsString()).doesNotContain("<script>");

        mvc.perform(get("/api/v1/clients?status=DELETED_EVIL").header("Authorization", bearer(AdminRole.VIEWER)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("status"));
    }

    @Test
    void malformedJsonIsA400() throws Exception {
        mvc.perform(post("/api/v1/clients").contentType(MediaType.APPLICATION_JSON).content("{\"name\":")
                        .header("Authorization", bearer(AdminRole.ADMIN)))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        mvc.perform(post("/api/v1/backend-services").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rateLimitFailMode\":\"SOMETIMES\"}")
                        .header("Authorization", bearer(AdminRole.ADMIN)))
                .andExpect(status().isBadRequest());
    }

    // ---------------------------------------------------------------- error mapping

    @Test
    void domainErrorsMapToProblemDetails() throws Exception {
        when(clients.get(ID)).thenThrow(new ResourceNotFoundException("Client"));
        when(clients.update(eq(ID), any())).thenThrow(new ConflictException("The resource was changed."));
        when(accessGrants.grant(any(), any(), any()))
                .thenThrow(FieldErrorException.unknownReference("serviceId", "backend service"));
        when(backendServices.create(any())).thenThrow(FieldErrorException.invalid("targetUri", "targetUri blocked"));

        mvc.perform(get("/api/v1/clients/" + ID).header("Authorization", bearer(AdminRole.VIEWER)))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Client not found"));
        mvc.perform(write("PUT", "/api/v1/clients/" + ID, Map.of("name", "A", "version", 0))
                        .header("Authorization", bearer(AdminRole.ADMIN)))
                .andExpect(status().isConflict());
        mvc.perform(write("POST", "/api/v1/clients/" + ID + "/access", Map.of("serviceId", OTHER_ID))
                        .header("Authorization", bearer(AdminRole.ADMIN)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value("serviceId"));
        mvc.perform(write("POST", "/api/v1/backend-services", Map.of("name", "Orders", "routeId", "orders",
                        "pathPrefix", "/api/orders", "targetUri", "https://10.0.0.1"))
                        .header("Authorization", bearer(AdminRole.ADMIN)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("targetUri"));
    }

    @Test
    void concurrentUpdatesAndDatabaseOutagesAreMapped() throws Exception {
        when(rateLimits.update(eq(ID), any())).thenThrow(new OptimisticLockingFailureException("stale"));
        when(rateLimits.list(any(), any(), anyInt(), anyInt()))
                .thenThrow(new DataAccessResourceFailureException("connection refused to db-host:5432"));

        mvc.perform(write("PUT", "/api/v1/rate-limits/" + ID, Map.of("burstCapacity", 10, "replenishTokens", 5,
                        "replenishPeriodSeconds", 1, "enabled", true, "version", 0))
                        .header("Authorization", bearer(AdminRole.ADMIN)))
                .andExpect(status().isConflict());
        MvcResult outage = mvc.perform(get("/api/v1/rate-limits").header("Authorization", bearer(AdminRole.VIEWER)))
                .andExpect(status().isServiceUnavailable())
                .andReturn();
        assertThat(outage.getResponse().getContentAsString()).doesNotContain("db-host");
    }

    @Test
    void apiDocsNeedATokenByDefault() throws Exception {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isUnauthorized());
        mvc.perform(get("/swagger-ui.html")).andExpect(status().isUnauthorized());
    }

    // ---------------------------------------------------------------- helpers

    private MockHttpServletRequestBuilder write(String method, String path, Object body) {
        MockHttpServletRequestBuilder builder = switch (method) {
            case "POST" -> post(path);
            case "PUT" -> put(path);
            default -> request(HttpMethod.valueOf(method), path);
        };
        if (body != null) {
            builder.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        }
        return builder;
    }

    private String bearer(AdminRole role) {
        AdminUser admin = new AdminUser("richa", "$2a$04$hash", role);
        ReflectionTestUtils.setField(admin, "id", UUID.randomUUID());
        return "Bearer " + new JwtTokenService(encoder, properties, Clock.systemUTC()).issue(admin).value();
    }

    /** A correctly signed, otherwise valid token whose {@code roles} claim holds exactly {@code roles}. */
    private String tokenWithRoles(List<String> roles) {
        AdminSecurityProperties.Jwt settings = properties.jwt();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(settings.issuer())
                .audience(List.of(settings.audience()))
                .subject(UUID.randomUUID().toString())
                .claim(JwtConfiguration.USERNAME_CLAIM, "richa")
                .claim(JwtConfiguration.ROLES_CLAIM, roles)
                .issuedAt(NOW)
                .notBefore(NOW)
                .expiresAt(NOW.plusSeconds(600))
                .build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).type("JWT").build(),
                claims)).getTokenValue();
    }
}
