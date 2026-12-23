package com.richasingh.apigateway.admin.access;

import com.richasingh.apigateway.admin.backendservice.BackendServiceController;
import com.richasingh.apigateway.admin.client.ClientController;
import com.richasingh.apigateway.admin.shared.web.CurrentAdmin;
import com.richasingh.apigateway.admin.shared.web.ManagementApi;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Client-to-service access grants. Reads: {@code ADMIN} or {@code VIEWER}; writes: {@code ADMIN} only.
 */
@RestController
@ManagementApi
@PreAuthorize("hasAnyRole('ADMIN', 'VIEWER')")
@Tag(name = "Access grants", description = "Which client may call which backend service")
public class AccessGrantController {

    static final String CLIENT_GRANTS = ClientController.BASE_PATH + "/{clientId}/access";
    static final String SERVICE_GRANTS = BackendServiceController.BASE_PATH + "/{serviceId}/access";

    private final AccessGrantService service;

    public AccessGrantController(AccessGrantService service) {
        this.service = service;
    }

    @PostMapping(CLIENT_GRANTS)
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Allow a client to call a backend service")
    public ResponseEntity<AccessGrantResponse> grant(@PathVariable UUID clientId,
            @Valid @RequestBody AccessGrantRequest request, @AuthenticationPrincipal Jwt jwt) {
        AccessGrantResponse created = service.grant(clientId, request.serviceId(), CurrentAdmin.idOf(jwt).orElse(null));
        return ResponseEntity.created(URI.create(
                ClientController.BASE_PATH + "/" + clientId + "/access/" + created.serviceId())).body(created);
    }

    @GetMapping(CLIENT_GRANTS)
    @Operation(summary = "List the services a client may call")
    public List<AccessGrantResponse> listForClient(@PathVariable UUID clientId) {
        return service.listForClient(clientId);
    }

    @GetMapping(CLIENT_GRANTS + "/{serviceId}")
    @Operation(summary = "Get one access grant")
    public AccessGrantResponse get(@PathVariable UUID clientId, @PathVariable UUID serviceId) {
        return service.get(clientId, serviceId);
    }

    @DeleteMapping(CLIENT_GRANTS + "/{serviceId}")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Remove a client's access to a backend service")
    public ResponseEntity<Void> revoke(@PathVariable UUID clientId, @PathVariable UUID serviceId) {
        service.revoke(clientId, serviceId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping(SERVICE_GRANTS)
    @Operation(summary = "List the clients that may call a backend service")
    public List<AccessGrantResponse> listForService(@PathVariable UUID serviceId) {
        return service.listForService(serviceId);
    }
}
