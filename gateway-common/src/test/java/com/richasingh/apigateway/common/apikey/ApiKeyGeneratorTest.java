package com.richasingh.apigateway.common.apikey;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class ApiKeyGeneratorTest {

    private final ApiKeyGenerator generator = new ApiKeyGenerator();

    @Test
    void generatedKeyHasThePrefixAnd43Base64UrlCharacters() {
        GeneratedApiKey key = generator.generate();

        assertThat(key.value()).hasSize(47).startsWith("agw_");
        assertThat(key.value().substring(4)).matches("[A-Za-z0-9_-]{43}");
        assertThat(ApiKeyGenerator.isWellFormed(key.value())).isTrue();
    }

    @Test
    void displayPrefixIsTheFirst12CharactersAndFitsTheDatabaseColumn() {
        GeneratedApiKey key = generator.generate();

        assertThat(key.displayPrefix()).hasSize(12).isEqualTo(key.value().substring(0, 12));
        // Same rule as the CHECK constraint ck_api_keys_key_prefix_format.
        assertThat(key.displayPrefix()).matches("^[A-Za-z0-9_-]{4,12}$");
    }

    @Test
    void keysAreUnique() {
        Set<String> keys = new HashSet<>();
        for (int i = 0; i < 1_000; i++) {
            keys.add(generator.generate().value());
        }
        assertThat(keys).hasSize(1_000);
    }

    @Test
    void toStringNeverContainsTheSecret() {
        GeneratedApiKey key = generator.generate();

        assertThat(key.toString()).doesNotContain(key.value()).contains("****").contains(key.displayPrefix());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"agw_", "agw_short", "xyz_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "agw_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "agw_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "agw_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", "agw_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA+"})
    void malformedKeysAreRecognised(String candidate) {
        assertThat(ApiKeyGenerator.isWellFormed(candidate)).isFalse();
    }
}
