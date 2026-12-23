package com.richasingh.apigateway.admin.support;

import com.richasingh.apigateway.admin.backendservice.BackendService;
import com.richasingh.apigateway.admin.client.Client;
import java.util.UUID;
import org.springframework.test.util.ReflectionTestUtils;

/** Unsaved entities with an id, for unit tests that mock the repositories. */
public final class TestEntities {

    private TestEntities() {
    }

    public static Client client(String name) {
        return withId(new Client(name, null, null, null));
    }

    public static BackendService service(String routeId) {
        return withId(new BackendService(routeId + " service", routeId, "/api/" + routeId, "https://203.0.113.10"));
    }

    public static <T> T withId(T entity) {
        ReflectionTestUtils.setField(entity, "id", UUID.randomUUID());
        return entity;
    }

    public static <T> T withVersion(T entity, long version) {
        ReflectionTestUtils.setField(entity, "version", version);
        return entity;
    }
}
