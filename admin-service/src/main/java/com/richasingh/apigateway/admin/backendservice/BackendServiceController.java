package com.richasingh.apigateway.admin.backendservice;

import com.richasingh.apigateway.admin.shared.web.ManagementApi;
import com.richasingh.apigateway.admin.shared.web.PageResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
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
 * Management of backend services and their route settings. Reads: {@code ADMIN} or {@code VIEWER}; writes:
 * {@code ADMIN} only.
 */
@RestController
@ManagementApi
@RequestMapping(BackendServiceController.BASE_PATH)
@PreAuthorize("hasAnyRole('ADMIN', 'VIEWER')")
@Tag(name = "Backend services", description = "Upstream services and their gateway routes")
public class BackendServiceController {

    public static final String BASE_PATH = "/api/v1/backend-services";

    private final BackendServiceManagementService service;

    public BackendServiceController(BackendServiceManagementService service) {
        this.service = service;
    }

    @PostMapping
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Create a backend service (the target URL must pass the SSRF policy)")
    public ResponseEntity<BackendServiceResponse> create(@Valid @RequestBody BackendServiceRequests.Create request) {
        BackendServiceResponse created = service.create(request);
        return ResponseEntity.created(URI.create(BASE_PATH + "/" + created.id())).body(created);
    }

    @GetMapping
    @Operation(summary = "List backend services, ordered by path prefix")
    public PageResponse<BackendServiceResponse> list(
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = PageResponse.DEFAULT_SIZE) @Min(1) @Max(PageResponse.MAX_SIZE) int size) {
        return service.list(page, size);
    }

    @GetMapping("/{serviceId}")
    @Operation(summary = "Get a backend service")
    public BackendServiceResponse get(@PathVariable UUID serviceId) {
        return service.get(serviceId);
    }

    @PutMapping("/{serviceId}")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Replace a backend service's settings (requires the current version)")
    public BackendServiceResponse update(@PathVariable UUID serviceId,
            @Valid @RequestBody BackendServiceRequests.Update request) {
        return service.update(serviceId, request);
    }

    @DeleteMapping("/{serviceId}")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Delete a backend service with its access grants and rate limits")
    public ResponseEntity<Void> delete(@PathVariable UUID serviceId) {
        service.delete(serviceId);
        return ResponseEntity.noContent().build();
    }
}
