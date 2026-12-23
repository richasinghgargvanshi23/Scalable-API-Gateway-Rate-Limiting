package com.richasingh.apigateway.e2e.support;

import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Starts the {@link ComposeStack} before the first test class and keeps it in the root store, so every class uses
 * the same deployment. JUnit closes it ({@link AutoCloseable}) after the last class, which removes the stack.
 */
public final class StackExtension implements BeforeAllCallback {

    private static final ExtensionContext.Namespace NAMESPACE = ExtensionContext.Namespace.create(StackExtension.class);

    @Override
    public void beforeAll(ExtensionContext context) {
        ComposeStack stack = context.getRoot().getStore(NAMESPACE)
                .computeIfAbsent(ComposeStack.class, key -> ComposeStack.start(), ComposeStack.class);
        StackTestBase.use(stack);
    }
}
