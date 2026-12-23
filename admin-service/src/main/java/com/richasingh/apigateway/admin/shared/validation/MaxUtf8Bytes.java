package com.richasingh.apigateway.admin.shared.validation;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The annotated text must take at most {@link #value()} bytes when encoded as UTF-8.
 *
 * <p>Unlike {@code @Size}, which counts characters, this counts bytes: "€" is one character but three bytes.
 * {@code null} is valid; combine with {@code @NotNull}/{@code @NotBlank} when a value is required.
 */
@Documented
@Constraint(validatedBy = MaxUtf8BytesValidator.class)
@Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
public @interface MaxUtf8Bytes {

    /** Maximum number of UTF-8 bytes. */
    int value();

    String message() default "must be at most {value} bytes in UTF-8";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
