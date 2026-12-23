package com.richasingh.apigateway.admin.shared.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class PasswordPolicyTest {

    private static final String EURO = "\u20AC";          // 1 character, 3 bytes
    private static final String EMOJI = "\uD83D\uDE00";   // 1 code point (2 Java chars), 4 bytes

    @Test
    void lengthIsCountedInUtf8Bytes() {
        assertThat(PasswordPolicy.utf8Length("a".repeat(72))).isEqualTo(72);
        assertThat(PasswordPolicy.utf8Length(EURO.repeat(25))).isEqualTo(75);
        assertThat(PasswordPolicy.utf8Length(EMOJI.repeat(18))).isEqualTo(72);
    }

    @Test
    void bcryptLimitIs72Bytes() {
        assertThat(PasswordPolicy.fitsBcrypt("a".repeat(72))).isTrue();
        assertThat(PasswordPolicy.fitsBcrypt("a".repeat(73))).isFalse();
        assertThat(PasswordPolicy.fitsBcrypt(EURO.repeat(24))).isTrue();
        assertThat(PasswordPolicy.fitsBcrypt(EURO.repeat(25))).isFalse();
        assertThat(PasswordPolicy.fitsBcrypt(EMOJI.repeat(18))).isTrue();
        assertThat(PasswordPolicy.fitsBcrypt(EMOJI.repeat(19))).isFalse();
        assertThat(PasswordPolicy.fitsBcrypt(null)).isFalse();
    }

    @Test
    void guardThrowsWithoutRevealingThePassword() {
        String tooLong = "secret-" + "x".repeat(70);

        assertThatThrownBy(() -> PasswordPolicy.requireFitsBcrypt(tooLong))
                .isInstanceOf(PasswordPolicy.PasswordTooLongException.class)
                .hasMessageNotContaining(tooLong)
                .hasMessageContaining("72 bytes");
        assertThatNoException().isThrownBy(() -> PasswordPolicy.requireFitsBcrypt("a".repeat(72)));
    }

    @Test
    void newPasswordNeedsTwelveCharactersAndAtMost72Bytes() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> PasswordPolicy.requireValidNewPassword("a".repeat(11), "PW"))
                .withMessage("PW must be at least 12 characters long");
        assertThatNoException().isThrownBy(() -> PasswordPolicy.requireValidNewPassword("a".repeat(12), "PW"));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> PasswordPolicy.requireValidNewPassword("a".repeat(73), "PW"))
                .withMessage("PW must be at most 72 bytes in UTF-8");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> PasswordPolicy.requireValidNewPassword("   ", "PW"))
                .withMessage("PW must not be blank");
    }

    @Test
    void minimumLengthCountsCharactersNotJavaChars() {
        // 11 emoji are 22 Java chars but only 11 characters: too short.
        assertThatIllegalArgumentException()
                .isThrownBy(() -> PasswordPolicy.requireValidNewPassword(EMOJI.repeat(11), "PW"));
        // 12 emoji are 12 characters and 48 bytes: accepted.
        assertThatNoException().isThrownBy(() -> PasswordPolicy.requireValidNewPassword(EMOJI.repeat(12), "PW"));
    }
}
