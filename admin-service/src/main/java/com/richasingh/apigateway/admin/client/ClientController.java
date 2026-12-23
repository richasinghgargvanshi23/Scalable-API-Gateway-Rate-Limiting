package com.richasingh.apigateway.admin.client;

import com.richasingh.apigateway.admin.shared.web.CurrentAdmin;
import com.richasingh.apigateway.admin.shared.web.ManagementApi;
import com.richasingh.apigateway.admin.shared.web.PageResponse;
import com.richasingh.apigateway.common.model.ClientStatus;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Management of API clients. Reads: {@code ADMIN} or {@code VIEWER}; writes: {@code ADMIN} only.
 */
@RestController
@ManagementApi
@RequestMapping(ClientController.BASE_PATH)
@PreAuthorize("hasAnyRole('ADMIN', 'VIEWER')")
@Tag(name = "Clients", description = "API consumers of the gateway")
public class ClientController {

    public static final String BASE_PATH = "/api/v1/clients";

    private final ClientManagementService service;

    public ClientController(ClientManagementService service) {
        this.service = service;
    }

    @PostMapping
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Create a client")
    public ResponseEntity<ClientResponse> create(@Valid @RequestBody ClientRequests.Create request,
            @AuthenticationPrincipal Jwt jwt) {
        ClientResponse created = service.create(request, CurrentAdmin.idOf(jwt).orElse(null));
        return ResponseEntity.created(URI.create(BASE_PATH + "/" + created.id())).body(created);
    }

    @GetMapping
    @Operation(summary = "List clients, ordered by name")
    public PageResponse<ClientResponse> list(
            @RequestParam(required = false) ClientStatus status,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = PageResponse.DEFAULT_SIZE) @Min(1) @Max(PageResponse.MAX_SIZE) int size) {
        return service.list(status, page, size);
    }

    @GetMapping("/{clientId}")
    @Operation(summary = "Get a client")
    public ClientResponse get(@PathVariable UUID clientId) {
        return service.get(clientId);
    }

    @PutMapping("/{clientId}")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Replace a client's details (requires the current version)")
    public ClientResponse update(@PathVariable UUID clientId, @Valid @RequestBody ClientRequests.Update request) {
        return service.update(clientId, request);
    }

    @PostMapping("/{clientId}/suspend")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Suspend a client: all of its requests are rejected")
    public ClientResponse suspend(@PathVariable UUID clientId) {
        return service.suspend(clientId);
    }

    @PostMapping("/{clientId}/activate")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Re-activate a suspended client")
    public ClientResponse activate(@PathVariable UUID clientId) {
        return service.activate(clientId);
    }

    @DeleteMapping("/{clientId}")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Delete a client with its keys, grants and rate limits")
    public ResponseEntity<Void> delete(@PathVariable UUID clientId) {
        service.delete(clientId);
        return ResponseEntity.noContent().build();
    }
}
