package com.richasingh.apigateway.admin.auth;

import com.richasingh.apigateway.admin.security.RequestBodyTooLargeException;
import com.richasingh.apigateway.admin.shared.security.PasswordPolicy;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Turns login failures into RFC 9457 problem-detail responses.
 *
 * <p>No response contains a submitted value: validation errors name the field and the rule only, so a
 * password can never be echoed back.
 */
@RestControllerAdvice(assignableTypes = AuthController.class)
public class AuthExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(AuthExceptionHandler.class);

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ProblemDetail invalidRequest(MethodArgumentNotValidException ex) {
        List<Map<String, String>> errors = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> Map.of("field", error.getField(),
                        "message", String.valueOf(error.getDefaultMessage())))
                .toList();
        return validationProblem(errors);
    }

    @ExceptionHandler(PasswordPolicy.PasswordTooLongException.class)
    ProblemDetail passwordTooLong(PasswordPolicy.PasswordTooLongException ex) {
        return validationProblem(List.of(Map.of("field", "password",
                "message", "must be at most " + PasswordPolicy.MAX_BYTES + " bytes in UTF-8")));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ProblemDetail unreadableBody(HttpMessageNotReadableException ex) {
        if (causedByOversizedBody(ex)) {
            return tooLarge();
        }
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "The request body is not valid JSON");
    }

    /** A chunked body that grew past the limit while it was being read (see {@code LoginBodySizeLimitFilter}). */
    @ExceptionHandler(RequestBodyTooLargeException.class)
    ProblemDetail bodyTooLarge(RequestBodyTooLargeException ex) {
        return tooLarge();
    }

    @ExceptionHandler(BadCredentialsException.class)
    ProblemDetail badCredentials(BadCredentialsException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNAUTHORIZED, AdminLoginService.INVALID_CREDENTIALS);
    }

    @ExceptionHandler(AccountLockedException.class)
    ResponseEntity<ProblemDetail> locked(AccountLockedException ex) {
        return retryLater(HttpStatus.TOO_MANY_REQUESTS, "Too many failed login attempts. Try again later.", ex);
    }

    @ExceptionHandler(LoginRateLimitedException.class)
    ResponseEntity<ProblemDetail> rateLimited(LoginRateLimitedException ex) {
        return retryLater(HttpStatus.TOO_MANY_REQUESTS, "Too many login requests. Try again later.", ex);
    }

    @ExceptionHandler(LoginCapacityExceededException.class)
    ResponseEntity<ProblemDetail> capacityExceeded(LoginCapacityExceededException ex) {
        return retryLater(HttpStatus.SERVICE_UNAVAILABLE, "Login is busy. Try again shortly.", ex);
    }

    @ExceptionHandler(LoginUnavailableException.class)
    ProblemDetail unavailable(LoginUnavailableException ex) {
        log.warn("Admin login unavailable: {}",
                ex.getCause() == null ? "unknown cause" : ex.getCause().getClass().getSimpleName());
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                "Login is temporarily unavailable. Try again later.");
    }

    private static ResponseEntity<ProblemDetail> retryLater(HttpStatus status, String detail,
            LoginRejectedException ex) {
        return ResponseEntity.status(status)
                .header(HttpHeaders.RETRY_AFTER, Long.toString(ex.getRetryAfterSeconds()))
                .body(ProblemDetail.forStatusAndDetail(status, detail));
    }

    private static ProblemDetail tooLarge() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONTENT_TOO_LARGE, "The request body is too large");
    }

    private static boolean causedByOversizedBody(Throwable ex) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof RequestBodyTooLargeException) {
                return true;
            }
            if (cause.getCause() == cause) {
                return false;
            }
        }
        return false;
    }

    private static ProblemDetail validationProblem(List<Map<String, String>> errors) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Request validation failed");
        problem.setProperty("errors", errors);
        return problem;
    }
}
