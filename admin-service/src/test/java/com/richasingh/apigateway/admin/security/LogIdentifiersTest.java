package com.richasingh.apigateway.admin.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.admin.support.TestSecrets;
import com.richasingh.apigateway.admin.support.TestSecurityProperties;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

class LogIdentifiersTest {

    private final String secret = TestSecrets.jwtSecret();
    private final LogIdentifiers identifiers = new LogIdentifiers(TestSecurityProperties.defaults().secret(secret).build());

    @Test
    void identifierIsStableShortAndNeverContainsTheUsername() {
        String id = identifiers.forUsername("richa.admin");

        assertThat(id).matches("user#[0-9a-f]{12}").doesNotContain("richa");
        assertThat(identifiers.forUsername("richa.admin")).isEqualTo(id);
        assertThat(identifiers.forUsername("richa.admin2")).isNotEqualTo(id);
    }

    @Test
    void identifierIsHmacSha256WithAKeyDerivedFromTheJwtSecret() throws Exception {
        byte[] jwtKey = Base64.getDecoder().decode(secret);
        byte[] logKey = hmac(jwtKey, "apigateway-admin/log-identifier/v1");
        String expected = "user#" + HexFormat.of().formatHex(hmac(logKey, "richa")).substring(0, 12);

        assertThat(identifiers.forUsername("richa")).isEqualTo(expected);
    }

    @Test
    void rotatingTheJwtSecretChangesTheIdentifiers() {
        LogIdentifiers rotated = new LogIdentifiers(TestSecurityProperties.defaults().build());

        assertThat(rotated.forUsername("richa")).isNotEqualTo(identifiers.forUsername("richa"));
    }

    @Test
    void toStringNeverExposesTheKey() {
        assertThat(identifiers.toString()).isEqualTo("LogIdentifiers[HmacSHA256, key=****]").doesNotContain(secret);
    }

    private static byte[] hmac(byte[] key, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    }
}
