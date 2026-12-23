package com.richasingh.apigateway.admin.shared.security;

import java.nio.charset.StandardCharsets;

/**
 * Password rules shared by login and bootstrap.
 *
 * <p>BCrypt only uses the first 72 <em>bytes</em> of a password, and Spring Security 7's BCrypt rejects longer
 * input with an exception. The limit is therefore checked on the UTF-8 byte length, not the character count:
 * one character can take up to four bytes. No method here ever includes the password in a message.
 */
public final class PasswordPolicy {

    /** BCrypt's input limit. */
    public static final int MAX_BYTES = 72;

    /** Minimum length for passwords the system sets (the bootstrap administrator's password). */
    public static final int MIN_NEW_PASSWORD_LENGTH = 12;

    private PasswordPolicy() {
    }

    /**
     * @return the number of bytes {@code password} takes in UTF-8
     */
    public static int utf8Length(CharSequence password) {
        return password.toString().getBytes(StandardCharsets.UTF_8).length;
    }

    /**
     * @return true if BCrypt can hash {@code password} without truncation or error
     */
    public static boolean fitsBcrypt(CharSequence password) {
        return password != null && utf8Length(password) <= MAX_BYTES;
    }

    /**
     * Guard used immediately before a password reaches BCrypt.
     *
     * @throws PasswordTooLongException if the password is longer than {@value #MAX_BYTES} UTF-8 bytes
     */
    public static void requireFitsBcrypt(CharSequence password) {
        if (!fitsBcrypt(password)) {
            throw new PasswordTooLongException();
        }
    }

    /**
     * Rules for a password the system will store: at least {@value #MIN_NEW_PASSWORD_LENGTH} characters
     * (Unicode code points) and at most {@value #MAX_BYTES} UTF-8 bytes.
     *
     * @param label how to name the password in the error message (never its value)
     * @throws IllegalArgumentException naming the broken rule
     */
    public static void requireValidNewPassword(CharSequence password, String label) {
        if (password == null || password.toString().isBlank()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
        String value = password.toString();
        if (value.codePointCount(0, value.length()) < MIN_NEW_PASSWORD_LENGTH) {
            throw new IllegalArgumentException(
                    label + " must be at least " + MIN_NEW_PASSWORD_LENGTH + " characters long");
        }
        if (!fitsBcrypt(value)) {
            throw new IllegalArgumentException(label + " must be at most " + MAX_BYTES + " bytes in UTF-8");
        }
    }

    /** Thrown when a password would exceed BCrypt's 72-byte limit. The message never contains the password. */
    public static final class PasswordTooLongException extends IllegalArgumentException {

        public PasswordTooLongException() {
            super("Password must be at most " + MAX_BYTES + " bytes in UTF-8");
        }
    }
}
