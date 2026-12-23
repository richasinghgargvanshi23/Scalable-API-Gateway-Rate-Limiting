package com.richasingh.apigateway.common.apikey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class ApiKeyHasherTest {

    private static byte[] pepper() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }

    @Test
    void matchesTheRfc4231ReferenceVectorForALongKey() {
        // RFC 4231, test case 6: 131-byte key of 0xaa.
        byte[] key = new byte[131];
        Arrays.fill(key, (byte) 0xaa);
        ApiKeyHasher hasher = new ApiKeyHasher(key);

        assertThat(hasher.hash("Test Using Larger Than Block-Size Key - Hash Key First"))
                .isEqualTo("60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54");
    }

    @Test
    void hashIs64LowerCaseHexCharactersAndDeterministic() {
        ApiKeyHasher hasher = new ApiKeyHasher(pepper());
        String key = new ApiKeyGenerator().generate().value();

        String hash = hasher.hash(key);
        assertThat(hash).matches("^[0-9a-f]{64}$").isEqualTo(hasher.hash(key));
    }

    @Test
    void differentPeppersGiveDifferentHashes() {
        String key = new ApiKeyGenerator().generate().value();

        assertThat(new ApiKeyHasher(pepper()).hash(key)).isNotEqualTo(new ApiKeyHasher(pepper()).hash(key));
    }

    @Test
    void pepperIsCopiedSoLaterChangesToTheArrayHaveNoEffect() {
        byte[] pepper = pepper();
        ApiKeyHasher hasher = new ApiKeyHasher(pepper);
        String before = hasher.hash("agw_x");

        Arrays.fill(pepper, (byte) 0);
        assertThat(hasher.hash("agw_x")).isEqualTo(before);
    }

    @Test
    void shortPepperIsRejected() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new ApiKeyHasher("short".getBytes(StandardCharsets.UTF_8)))
                .withMessageContaining("at least 32 bytes");
    }

    @Test
    void toStringNeverContainsThePepper() {
        assertThat(new ApiKeyHasher(pepper()).toString()).isEqualTo("ApiKeyHasher[pepper=****]");
    }
}
