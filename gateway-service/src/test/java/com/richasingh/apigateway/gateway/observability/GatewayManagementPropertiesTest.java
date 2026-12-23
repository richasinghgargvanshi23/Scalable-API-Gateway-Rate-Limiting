package com.richasingh.apigateway.gateway.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.SecureRandom;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class GatewayManagementPropertiesTest {

    private static String randomToken(int bytes) {
        byte[] value = new byte[bytes];
        new SecureRandom().nextBytes(value);
        return Base64.getEncoder().encodeToString(value);
    }

    @Test
    void aValidTokenIsAcceptedAndOnlyItselfMatches() {
        String token = randomToken(32);
        GatewayManagementProperties properties = new GatewayManagementProperties(token);

        assertThat(properties.managementToken().matches(token)).isTrue();
        assertThat(properties.managementToken().matches(randomToken(32))).isFalse();
    }

    @Test
    void startupFailsWithoutAStrongTokenAndNeverEchoesIt() {
        String weak = randomToken(31);
        for (String invalid : new String[] {null, "", "   ", weak, "not base64 at all!"}) {
            assertThatThrownBy(() -> new GatewayManagementProperties(invalid))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(GatewayManagementProperties.SETTING);
        }
        assertThatThrownBy(() -> new GatewayManagementProperties(weak)).message().doesNotContain(weak);
    }

    @Test
    void theTokenIsNeverPrinted() {
        String token = randomToken(48);
        assertThat(new GatewayManagementProperties(token).toString()).doesNotContain(token)
                .isEqualTo("GatewayManagementProperties[token=****]");
        assertThat(new GatewayManagementProperties(token).managementToken().toString()).doesNotContain(token);
    }
}
