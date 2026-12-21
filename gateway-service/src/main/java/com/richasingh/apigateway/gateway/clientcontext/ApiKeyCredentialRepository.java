package com.richasingh.apigateway.gateway.clientcontext;

import static com.richasingh.apigateway.gateway.shared.persistence.R2dbcRows.required;

import com.richasingh.apigateway.common.model.ApiKeyStatus;
import com.richasingh.apigateway.common.model.ClientStatus;
import io.r2dbc.spi.Readable;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Mono;

/**
 * Non-blocking lookup of API key credentials (R2DBC).
 *
 * <p>One indexed query joins the key with its client, so authenticating a key never needs a second round trip.
 */
@Repository
public class ApiKeyCredentialRepository {

    static final String FIND_BY_KEY_HASH_SQL = """
            SELECT k.id         AS api_key_id,
                   k.client_id  AS client_id,
                   k.status     AS key_status,
                   k.expires_at AS expires_at,
                   c.status     AS client_status
            FROM api_keys k
                     JOIN clients c ON c.id = k.client_id
            WHERE k.key_hash = :keyHash
            """;

    private final DatabaseClient databaseClient;

    public ApiKeyCredentialRepository(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    /**
     * @param keyHash lower-case hex HMAC-SHA256 of the presented key
     * @return the credential, or an empty {@link Mono} if no key has this hash
     */
    public Mono<ApiKeyCredential> findByKeyHash(String keyHash) {
        Objects.requireNonNull(keyHash, "keyHash must not be null");
        return databaseClient.sql(FIND_BY_KEY_HASH_SQL)
                .bind("keyHash", keyHash)
                .map(ApiKeyCredentialRepository::toCredential)
                .one();
    }

    static ApiKeyCredential toCredential(Readable row) {
        return new ApiKeyCredential(
                required(row, "api_key_id", UUID.class),
                required(row, "client_id", UUID.class),
                ApiKeyStatus.valueOf(required(row, "key_status", String.class)),
                row.get("expires_at", Instant.class),
                ClientStatus.valueOf(required(row, "client_status", String.class)));
    }
}
