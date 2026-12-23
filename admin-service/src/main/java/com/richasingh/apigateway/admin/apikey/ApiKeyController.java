package com.richasingh.apigateway.admin.apikey;

import com.richasingh.apigateway.admin.client.ClientController;
import com.richasingh.apigateway.admin.shared.web.ManagementApi;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * API keys of a client. Reads: {@code ADMIN} or {@code VIEWER} (never the key or its hash); writes: {@code ADMIN}.
 */
@RestController
@ManagementApi
@RequestMapping(ApiKeyController.BASE_PATH)
@PreAuthorize("hasAnyRole('ADMIN', 'VIEWER')")
@Tag(name = "API keys", description = "Keys clients use to call the gateway")
public class ApiKeyController {

    public static final String BASE_PATH = ClientController.BASE_PATH + "/{clientId}/api-keys";

    private final ApiKeyManagementService service;

    public ApiKeyController(ApiKeyManagementService service) {
        this.service = service;
    }

    /**
     * The response contains the full key, so it must never be stored by browsers or proxies.
     */
    @PostMapping
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Issue a key. The full key is returned only in this response.")
    public ResponseEntity<CreatedApiKeyResponse> create(@PathVariable UUID clientId,
            @Valid @RequestBody ApiKeyRequests.Create request) {
        CreatedApiKeyResponse created = service.create(clientId, request);
        return ResponseEntity
                .created(URI.create(ClientController.BASE_PATH + "/" + clientId + "/api-keys/" + created.id()))
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .body(created);
    }

    @GetMapping
    @Operation(summary = "List a client's keys, newest first (without secrets)")
    public List<ApiKeyResponse> list(@PathVariable UUID clientId) {
        return service.list(clientId);
    }

    @GetMapping("/{keyId}")
    @Operation(summary = "Get one key of a client (without secrets)")
    public ApiKeyResponse get(@PathVariable UUID clientId, @PathVariable UUID keyId) {
        return service.get(clientId, keyId);
    }

    @PostMapping("/{keyId}/revoke")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Revoke a key permanently")
    public ApiKeyResponse revoke(@PathVariable UUID clientId, @PathVariable UUID keyId) {
        return service.revoke(clientId, keyId);
    }
}
