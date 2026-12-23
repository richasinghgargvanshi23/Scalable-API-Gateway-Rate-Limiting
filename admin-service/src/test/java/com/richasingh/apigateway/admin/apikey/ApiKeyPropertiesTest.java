package com.richasingh.apigateway.admin.apikey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.richasingh.apigateway.admin.support.TestSecrets;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class ApiKeyPropertiesTest {

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    void aMissingPepperStopsStartupAndNamesTheEnvironmentVariable(String pepper) {
        assertThatIllegalArgumentException().isThrownBy(() -> new ApiKeyProperties(pepper))
                .withMessageContaining("API_KEY_PEPPER");
    }

    @Test
    void aPepperShorterThan32BytesIsRejected() {
        String shortPepper = TestSecrets.jwtSecretOfBytes(31);

        assertThatIllegalArgumentException().isThrownBy(() -> new ApiKeyProperties(shortPepper))
                .withMessageContaining("at least 32 bytes")
                .withMessageNotContaining(shortPepper);
    }

    @Test
    void invalidBase64IsRejectedWithoutEchoingTheValue() {
        String notBase64 = "not*base64*" + "x".repeat(40);

        assertThatIllegalArgumentException().isThrownBy(() -> new ApiKeyProperties(notBase64))
                .withMessageContaining("Base64")
                .withMessageNotContaining(notBase64);
    }

    @Test
    void aValidPepperDecodesAndIsNeverPrinted() {
        String pepper = TestSecrets.apiKeyPepper();
        ApiKeyProperties properties = new ApiKeyProperties(pepper);

        assertThat(properties.pepperBytes()).isEqualTo(Base64.getDecoder().decode(pepper));
        assertThat(properties.toString()).doesNotContain(pepper).contains("****");
    }
}
