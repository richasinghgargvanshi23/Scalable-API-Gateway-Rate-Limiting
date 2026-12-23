package com.richasingh.apigateway.admin.apikey;

import com.richasingh.apigateway.admin.client.Client;
import com.richasingh.apigateway.admin.client.ClientRepository;
import com.richasingh.apigateway.admin.event.ConfigChange;
import com.richasingh.apigateway.admin.shared.web.ConflictException;
import com.richasingh.apigateway.admin.shared.web.FieldErrorException;
import com.richasingh.apigateway.admin.shared.web.ResourceNotFoundException;
import com.richasingh.apigateway.common.apikey.ApiKeyGenerator;
import com.richasingh.apigateway.common.apikey.ApiKeyHasher;
import com.richasingh.apigateway.common.apikey.GeneratedApiKey;
import com.richasingh.apigateway.common.model.ApiKeyStatus;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Issuing and revoking API keys (architecture section 7.1).
 *
 * <ul>
 *   <li>A key is generated from 32 random bytes, and only {@code HMAC-SHA256(pepper, key)} and a 12-character
 *       display prefix are stored. The full key is returned once, in the creation response, and never logged.</li>
 *   <li>Keys are always addressed through their client ({@code /clients/{clientId}/api-keys/{keyId}}); a key of
 *       another client is reported as not found.</li>
 *   <li>Revocation is permanent and is announced to the gateways after commit, with the key's hash so their caches
 *       can evict it.</li>
 * </ul>
 */
@Service
@Transactional
public class ApiKeyManagementService {

    static final String RESOURCE = "API key";
    static final Duration MIN_LIFETIME = Duration.ofMinutes(1);
    private static final Logger log = LoggerFactory.getLogger(ApiKeyManagementService.class);

    private final ApiKeyRepository apiKeys;
    private final ClientRepository clients;
    private final ApiKeyGenerator generator;
    private final ApiKeyHasher hasher;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    public ApiKeyManagementService(ApiKeyRepository apiKeys, ClientRepository clients, ApiKeyGenerator generator,
            ApiKeyHasher hasher, ApplicationEventPublisher events, Clock clock) {
        this.apiKeys = apiKeys;
        this.clients = clients;
        this.generator = generator;
        this.hasher = hasher;
        this.events = events;
        this.clock = clock;
    }

    public CreatedApiKeyResponse create(UUID clientId, ApiKeyRequests.Create request) {
        Client client = clients.findById(clientId).orElseThrow(() -> new ResourceNotFoundException("Client"));
        Instant expiresAt = request.expiresAt();
        if (expiresAt != null && expiresAt.isBefore(clock.instant().plus(MIN_LIFETIME))) {
            throw FieldErrorException.invalid("expiresAt", "must be at least one minute in the future");
        }
        GeneratedApiKey generated = generator.generate();
        ApiKey key = apiKeys.saveAndFlush(new ApiKey(client, request.name(), generated.displayPrefix(),
                hasher.hash(generated.value()), expiresAt));
        log.info("API key {} ({}) issued for client {}", key.getId(), key.getKeyPrefix(), clientId);
        return CreatedApiKeyResponse.from(key, generated.value());
    }

    @Transactional(readOnly = true)
    public List<ApiKeyResponse> list(UUID clientId) {
        if (!clients.existsById(clientId)) {
            throw new ResourceNotFoundException("Client");
        }
        return apiKeys.findAllByClient_IdOrderByCreatedAtDesc(clientId).stream()
                .map(ApiKeyResponse::from)
                .toList();
    }

    @Transactional(readOnly = true)
    public ApiKeyResponse get(UUID clientId, UUID keyId) {
        return ApiKeyResponse.from(find(clientId, keyId));
    }

    /**
     * @throws ConflictException if the key is already revoked (revocation is permanent and recorded once)
     */
    public ApiKeyResponse revoke(UUID clientId, UUID keyId) {
        ApiKey key = find(clientId, keyId);
        if (key.getStatus() == ApiKeyStatus.REVOKED) {
            throw new ConflictException("The API key is already revoked.");
        }
        key.revoke(clock.instant());
        apiKeys.flush();
        events.publishEvent(ConfigChange.apiKeyRevoked(clientId, keyId, key.getKeyHash()));
        log.info("API key {} of client {} revoked", keyId, clientId);
        return ApiKeyResponse.from(key);
    }

    private ApiKey find(UUID clientId, UUID keyId) {
        return apiKeys.findByIdAndClient_Id(keyId, clientId).orElseThrow(() -> new ResourceNotFoundException(RESOURCE));
    }
}
