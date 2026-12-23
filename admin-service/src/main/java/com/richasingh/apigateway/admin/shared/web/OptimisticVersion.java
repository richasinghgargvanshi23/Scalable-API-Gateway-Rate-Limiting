package com.richasingh.apigateway.admin.shared.web;

/**
 * Compares the version a client read with the current version of an entity before it is changed.
 *
 * <p>Updates must send back the {@code version} they received. A mismatch means someone else changed the resource
 * in the meantime, so the update is refused with 409 instead of silently overwriting their change. The JPA
 * {@code @Version} check at flush time covers the remaining window between this comparison and the commit.
 */
public final class OptimisticVersion {

    public static final String STALE_MESSAGE =
            "The resource was changed by another request. Reload it and apply your change again.";

    private OptimisticVersion() {
    }

    public static void require(long currentVersion, long expectedVersion) {
        if (currentVersion != expectedVersion) {
            throw new ConflictException(STALE_MESSAGE);
        }
    }
}
