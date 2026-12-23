package com.richasingh.apigateway.admin.ratelimit;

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
 * Management of Token Bucket rate-limit policies. Reads: {@code ADMIN} or {@code VIEWER}; writes: {@code ADMIN}.
 */
@RestController
@ManagementApi
@RequestMapping(RateLimitController.BASE_PATH)
@PreAuthorize("hasAnyRole('ADMIN', 'VIEWER')")
@Tag(name = "Rate limits", description = "Token Bucket policies per client, service or client and service")
public class RateLimitController {

    public static final String BASE_PATH = "/api/v1/rate-limits";

    private final RateLimitManagementService service;

    public RateLimitController(RateLimitManagementService service) {
        this.service = service;
    }

    @PostMapping
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Create a rate-limit policy for a client, a service, or a client on a service")
    public ResponseEntity<RateLimitResponse> create(@Valid @RequestBody RateLimitRequests.Create request) {
        RateLimitResponse created = service.create(request);
        return ResponseEntity.created(URI.create(BASE_PATH + "/" + created.id())).body(created);
    }

    @GetMapping
    @Operation(summary = "List rate-limit policies, newest first, optionally filtered by client and/or service")
    public PageResponse<RateLimitResponse> list(
            @RequestParam(required = false) UUID clientId,
            @RequestParam(required = false) UUID serviceId,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = PageResponse.DEFAULT_SIZE) @Min(1) @Max(PageResponse.MAX_SIZE) int size) {
        return service.list(clientId, serviceId, page, size);
    }

    @GetMapping("/{policyId}")
    @Operation(summary = "Get a rate-limit policy")
    public RateLimitResponse get(@PathVariable UUID policyId) {
        return service.get(policyId);
    }

    @PutMapping("/{policyId}")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Replace a policy's limits and enabled flag (requires the current version)")
    public RateLimitResponse update(@PathVariable UUID policyId, @Valid @RequestBody RateLimitRequests.Update request) {
        return service.update(policyId, request);
    }

    @DeleteMapping("/{policyId}")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Delete a rate-limit policy")
    public ResponseEntity<Void> delete(@PathVariable UUID policyId) {
        service.delete(policyId);
        return ResponseEntity.noContent().build();
    }
}
