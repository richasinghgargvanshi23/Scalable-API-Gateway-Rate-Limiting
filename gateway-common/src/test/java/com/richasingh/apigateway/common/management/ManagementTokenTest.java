package com.richasingh.apigateway.common.management;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.security.SecureRandom;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class ManagementTokenTest {

    private static final String SETTING = "gateway.management.token (GATEWAY_MANAGEMENT_TOKEN)";
    private static final SecureRandom RANDOM = new SecureRandom();

    private static byte[] random(int bytes) {
        byte[] value = new byte[bytes];
        RANDOM.nextBytes(value);
        return value;
    }

    @Test
    void aBase64TokenOfAtLeast32BytesMatchesOnlyItself() {
        String value = Base64.getEncoder().encodeToString(random(32));
        ManagementToken token = ManagementToken.of(value, SETTING);

        assertThat(token.matches(value)).isTrue();
        assertThat(token.matches(Base64.getEncoder().encodeToString(random(32)))).isFalse();
        assertThat(token.matches(value.substring(1))).isFalse();
        assertThat(token.matches(value + "A")).isFalse();
        assertThat(token.matches(value.toLowerCase())).isFalse();
        assertThat(token.matches("")).isFalse();
        assertThat(token.matches(null)).isFalse();
        assertThat(token.matches("x".repeat(ManagementToken.MAX_LENGTH + 1))).isFalse();
    }

    @Test
    void urlSafeAndUnpaddedTokensAreAcceptedAndSurroundingWhitespaceIsIgnored() {
        byte[] bytes = random(48);
        String urlSafe = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        assertThat(ManagementToken.of(urlSafe, SETTING).matches(urlSafe)).isTrue();

        String standard = Base64.getEncoder().encodeToString(bytes);
        ManagementToken fromFile = ManagementToken.of("  " + standard + "\n", SETTING);
        assertThat(fromFile.matches(standard)).isTrue();
    }

    @Test
    void missingShortOrNonBase64TokensAreRefusedWithoutEchoingTheValue() {
        assertThatIllegalArgumentException().isThrownBy(() -> ManagementToken.of(null, SETTING))
                .withMessageContaining(SETTING).withMessageContaining("is required");
        assertThatIllegalArgumentException().isThrownBy(() -> ManagementToken.of("   ", SETTING))
                .withMessageContaining("is required");

        String shortToken = Base64.getEncoder().encodeToString(random(31));
        assertThatIllegalArgumentException().isThrownBy(() -> ManagementToken.of(shortToken, SETTING))
                .withMessageContaining("at least 32 bytes").withMessageNotContaining(shortToken);

        // 44 characters but not Base64 (contains characters outside both alphabets): never accepted as text.
        String notBase64 = "this-is-not-base64!!this-is-not-base64!!abcd";
        assertThatIllegalArgumentException().isThrownBy(() -> ManagementToken.of(notBase64, SETTING))
                .withMessageContaining("Base64").withMessageNotContaining(notBase64);

        // '-' (URL-safe) and '+' (standard) together belong to neither alphabet.
        String mixedAlphabets = "-" + Base64.getEncoder().encodeToString(random(33)) + "+";
        assertThatIllegalArgumentException().isThrownBy(() -> ManagementToken.of(mixedAlphabets, SETTING))
                .withMessageNotContaining(mixedAlphabets);

        String wrongPadding = Base64.getEncoder().encodeToString(random(32)) + "===";
        assertThatIllegalArgumentException().isThrownBy(() -> ManagementToken.of(wrongPadding, SETTING));

        String tooLong = "A".repeat(ManagementToken.MAX_LENGTH + 4);
        assertThatIllegalArgumentException().isThrownBy(() -> ManagementToken.of(tooLong, SETTING))
                .withMessageContaining("too long");
    }

    @Test
    void bearerCredentialsAreReadCaseInsensitivelyAndOtherSchemesAreIgnored() {
        assertThat(ManagementToken.bearerCredentials("Bearer abc")).contains("abc");
        assertThat(ManagementToken.bearerCredentials("bEARER   abc  ")).contains("abc");
        assertThat(ManagementToken.bearerCredentials("Bearer ")).contains("");
        assertThat(ManagementToken.bearerCredentials("Basic dXNlcjpwYXNz")).isEmpty();
        assertThat(ManagementToken.bearerCredentials("Bearer")).isEmpty();
        assertThat(ManagementToken.bearerCredentials("Bearerabc")).isEmpty();
        assertThat(ManagementToken.bearerCredentials(null)).isEmpty();
    }

    @Test
    void toStringNeverRevealsTheToken() {
        String value = Base64.getEncoder().encodeToString(random(32));
        assertThat(ManagementToken.of(value, SETTING).toString()).isEqualTo("ManagementToken[****]")
                .doesNotContain(value);
    }
}
