package com.richasingh.apigateway.e2e.support;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.extension.ExtendWith;

/** Base of every end-to-end test class: the running deployment, an administrator and the usual outside client. */
@ExtendWith(StackExtension.class)
public abstract class StackTestBase {

    protected static ComposeStack stack;
    protected static AdminApi admin;
    /** An outside client on the edge network with its own address (the host's requests all come from one). */
    protected static Probe client;

    static void use(ComposeStack running) {
        stack = running;
    }

    private static long adminLoginAt;

    /**
     * One administrator login shared by the classes (admin-service allows 20 logins per minute and address); renewed
     * after 10 minutes, well before the 15-minute token lifetime.
     */
    @BeforeAll
    static void connect() {
        if (admin == null || System.nanoTime() - adminLoginAt > java.util.concurrent.TimeUnit.MINUTES.toNanos(10)) {
            admin = AdminApi.asBootstrapAdmin(stack);
            adminLoginAt = System.nanoTime();
        }
        client = stack.sharedProbe("a");
    }

    /** URL through Nginx as the probe containers reach it (inside the edge network). */
    protected static String viaNginx(String path) {
        return "http://" + ComposeStack.NGINX_IP + ":8080" + path;
    }

    /** URL of one gateway directly (edge address), bypassing Nginx. */
    protected static String viaGateway(int instance, String path) {
        return "http://" + (instance == 1 ? ComposeStack.GATEWAY_1_IP : ComposeStack.GATEWAY_2_IP) + ":8080" + path;
    }
}
