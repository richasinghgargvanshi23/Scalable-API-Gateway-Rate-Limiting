package com.richasingh.apigateway.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.e2e.support.AdminApi;
import com.richasingh.apigateway.e2e.support.Http;
import com.richasingh.apigateway.e2e.support.Json;
import com.richasingh.apigateway.e2e.support.Scenario;
import com.richasingh.apigateway.e2e.support.Secrets;
import com.richasingh.apigateway.e2e.support.StackTestBase;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/** (1) Admin authentication and authorization on the published admin port. */
@Order(2)
class AdminAuthE2E extends StackTestBase {

    @Test
    void theBootstrapAdministratorLogsInAndHasTheAdminRole() {
        Http.Response me = admin.get("/api/v1/auth/me");
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.<String>json("$.username")).isEqualTo(Secrets.read("BOOTSTRAP_ADMIN_USERNAME"));
        assertThat(me.<List<String>>json("$.roles")).containsExactly("ADMIN");
    }

    @Test
    void aWrongPasswordAndAnUnknownUserAreRefused() {
        Http.Response wrong = AdminApi.login(stack, Secrets.read("BOOTSTRAP_ADMIN_USERNAME"), "not-the-password-1");
        Http.Response unknown = AdminApi.login(stack, "no-such-admin", "not-the-password-1");

        assertThat(wrong.status()).isEqualTo(401);
        assertThat(unknown.status()).isEqualTo(401);
        assertThat(wrong.body()).doesNotContain("accessToken");
        assertThat(unknown.body()).doesNotContain("accessToken");
    }

    @Test
    void theApiNeedsAValidUnalteredToken() {
        String url = stack.adminUrl() + "/api/v1/clients";
        String token = admin.token();
        String[] parts = token.split("\\.");
        // Change a character in the middle of the signature (the last character can carry unused padding bits).
        char[] signature = parts[2].toCharArray();
        int i = signature.length / 2;
        signature[i] = signature[i] == 'A' ? 'B' : 'A';
        String tampered = parts[0] + "." + parts[1] + "." + new String(signature);

        assertThat(Http.get(url, Map.of()).status()).isEqualTo(401);
        assertThat(Http.get(url, Map.of("Authorization", "Bearer not-a-jwt")).status()).isEqualTo(401);
        assertThat(Http.get(url, Map.of("Authorization", "Bearer " + Secrets.register(tampered))).status())
                .isEqualTo(401);
        assertThat(Http.get(url, Map.of("Authorization", "Bearer " + token)).status()).isEqualTo(200);
    }

    @Test
    void aGatewayApiKeyIsNotAnAdminCredentialAndAnAdminTokenIsNotAGatewayCredential() {
        Scenario scenario = Scenario.create(admin, client, "authx");
        try {
            assertThat(Http.get(stack.adminUrl() + "/api/v1/clients", Map.of("X-API-Key", scenario.key().value()))
                    .status()).isEqualTo(401);
            assertThat(Http.get(stack.nginxUrl() + scenario.path("/echo"),
                    Map.of("Authorization", "Bearer " + admin.token())).status()).isEqualTo(401);
            // The admin API is not reachable through Nginx and the gateways.
            Http.Response viaGateway = Http.get(stack.nginxUrl() + "/api/v1/clients",
                    Map.of("X-API-Key", scenario.key().value(), "Authorization", "Bearer " + admin.token()));
            assertThat(viaGateway.status()).isEqualTo(404);
            assertThat(viaGateway.<String>json("$.code")).isEqualTo("ROUTE_NOT_FOUND");
        } finally {
            scenario.delete(admin);
        }
    }

    @Test
    void aViewerCanReadButNotChange() {
        // There is no API for creating administrators, so the fixture is one row in admin_users: a VIEWER with the
        // bootstrap administrator's password hash (the password itself is never needed in SQL). Removed afterwards.
        String viewer = "e2e-viewer-" + Long.toHexString(System.nanoTime());
        stack.sql("INSERT INTO admin_users (username, password_hash, role) SELECT '" + viewer + "', password_hash, "
                + "'VIEWER' FROM admin_users WHERE username = '" + Secrets.read("BOOTSTRAP_ADMIN_USERNAME") + "'");
        try {
            AdminApi asViewer = AdminApi.as(stack, viewer, Secrets.read("BOOTSTRAP_ADMIN_PASSWORD"));

            assertThat(asViewer.<List<String>>getJson("/api/v1/auth/me", "$.roles")).containsExactly("VIEWER");
            assertThat(asViewer.get("/api/v1/clients").status()).isEqualTo(200);
            assertThat(asViewer.get("/api/v1/backend-services").status()).isEqualTo(200);
            assertThat(asViewer.post("/api/v1/clients", Json.obj("name", "e2e viewer attempt " + viewer))
                    .status()).isEqualTo(403);
            assertThat(asViewer.delete("/api/v1/backend-services/00000000-0000-0000-0000-000000000000").status())
                    .isEqualTo(403);
        } finally {
            stack.sql("DELETE FROM admin_users WHERE username = '" + viewer + "'");
        }
    }
}
