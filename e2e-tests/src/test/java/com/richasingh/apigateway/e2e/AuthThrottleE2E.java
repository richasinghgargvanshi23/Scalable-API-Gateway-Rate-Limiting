package com.richasingh.apigateway.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.e2e.support.ComposeStack;
import com.richasingh.apigateway.e2e.support.Probe;
import com.richasingh.apigateway.e2e.support.Scenario;
import com.richasingh.apigateway.e2e.support.StackTestBase;
import java.security.SecureRandom;
import java.util.Base64;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/**
 * (6) Failed-authentication throttling: 20 failures per caller address and minute (the default), counted in Redis by
 * the real client address that Nginx reports, so it holds across both gateways and cannot be dodged with a forged
 * {@code X-Forwarded-For}.
 */
@Order(5)
class AuthThrottleE2E extends StackTestBase {

    private static final int MAX_FAILURES = 20;
    private static final SecureRandom RANDOM = new SecureRandom();

    @Test
    void anAddressIsThrottledAfterTwentyFailuresWhileOtherClientsAreNot() {
        Scenario scenario = Scenario.create(admin, client, "throttle");
        // Fresh client containers, so no earlier failure counts.
        Probe attacker = stack.probe("throttle-attacker");
        Probe bystander = stack.probe("throttle-bystander");
        try {
            String url = viaNginx(scenario.path("/echo"));
            for (int i = 0; i < MAX_FAILURES; i++) {
                // Alternate forged X-Forwarded-For values: Nginx replaces the header, so they change nothing.
                assertThat(attacker.status(unknownKey(), url, "X-Forwarded-For: 203.0.113." + (i + 1)))
                        .as("failure %d", i + 1).isEqualTo(401);
            }
            String throttled = attacker.get(unknownKey(), url, "X-Forwarded-For: 198.51.100.7");
            assertThat(throttled).startsWith("HTTP/1.1 429").containsIgnoringCase("retry-after:")
                    .contains("\"code\":\"TOO_MANY_FAILED_ATTEMPTS\"");

            // Counted once, under the attacker's real address; nothing under the forged addresses or Nginx's.
            assertThat(stack.redis("GET", "apigw:auth-fail:" + attacker.ip())).isEqualTo(String.valueOf(MAX_FAILURES));
            // GET, not EXISTS: the Redis ACL allows only the commands the services use. A missing key reads as empty.
            assertThat(stack.redis("GET", "apigw:auth-fail:203.0.113.1")).isEmpty();
            assertThat(stack.redis("GET", "apigw:auth-fail:198.51.100.7")).isEmpty();
            assertThat(stack.redis("GET", "apigw:auth-fail:" + ComposeStack.NGINX_IP)).isEmpty();

            // Another client is not affected, and keeps its normal answers.
            assertThat(bystander.status(unknownKey(), url)).isEqualTo(401);
            assertThat(bystander.status(scenario.key().value(), url)).isEqualTo(200);
        } finally {
            scenario.delete(admin);
        }
    }

    /** A well-formed key that does not exist (only well-formed unknown keys are counted as failures). */
    private static String unknownKey() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return "agw_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
