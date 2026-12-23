package com.richasingh.apigateway.admin.shared.validation;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.admin.auth.LoginRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * {@code @MaxUtf8Bytes(72)} on {@link LoginRequest#password()}: the limit is in bytes, not characters.
 */
class MaxUtf8BytesValidatorTest {

    private static ValidatorFactory factory;
    private static Validator validator;

    @BeforeAll
    static void createValidator() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void closeFactory() {
        factory.close();
    }

    @ParameterizedTest(name = "{1} x \"{0}\" = {2} bytes -> valid: {3}")
    @CsvSource({
            "a, 72, 72, true",
            "a, 73, 73, false",
            "\u20AC, 24, 72, true",
            "\u20AC, 25, 75, false",
            "\uD83D\uDE00, 18, 72, true",
            "\uD83D\uDE00, 19, 76, false"
    })
    void passwordLimitIsMeasuredInUtf8Bytes(String character, int repeat, int expectedBytes, boolean valid) {
        String password = character.repeat(repeat);
        assertThat(password.getBytes(java.nio.charset.StandardCharsets.UTF_8)).hasSize(expectedBytes);

        Set<ConstraintViolation<LoginRequest>> violations = validator.validate(new LoginRequest("richa", password));

        if (valid) {
            assertThat(violations).isEmpty();
        } else {
            assertThat(violations).singleElement().satisfies(violation -> {
                assertThat(violation.getPropertyPath()).hasToString("password");
                assertThat(violation.getMessage()).isEqualTo("must be at most 72 bytes in UTF-8");
            });
        }
    }

    @Test
    void characterCountAloneWouldHaveAcceptedTheEuroCase() {
        // 25 characters is well under 72, yet 75 bytes: @Size(max = 72) would have let it through.
        assertThat("\u20AC".repeat(25)).hasSize(25);
    }

    @Test
    void nullIsLeftToNotBlank() {
        MaxUtf8BytesValidator byteValidator = new MaxUtf8BytesValidator();

        assertThat(byteValidator.isValid(null, null)).isTrue();
        assertThat(validator.validate(new LoginRequest("richa", null)))
                .extracting(violation -> violation.getPropertyPath().toString())
                .containsExactly("password");
    }

    @Test
    void loginRequestToStringHidesThePassword() {
        assertThat(new LoginRequest("richa", "my-secret-value").toString())
                .doesNotContain("my-secret-value")
                .contains("password=****");
    }
}
