package com.richasingh.apigateway.admin.shared.web;

import com.richasingh.apigateway.admin.shared.persistence.DataConstraintViolationException;
import com.richasingh.apigateway.admin.shared.persistence.DataIntegrityViolationTranslator;
import com.richasingh.apigateway.admin.shared.persistence.DatabaseConstraint;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * RFC 9457 problem-detail responses for the management API (controllers annotated with {@link ManagementApi}).
 *
 * <table>
 *   <caption>Status mapping</caption>
 *   <tr><th>Situation</th><th>Status</th></tr>
 *   <tr><td>Bean Validation failure, unreadable JSON, bad path/query value, unsafe target URL</td><td>400</td></tr>
 *   <tr><td>Unknown resource in the URL (also another client's API key)</td><td>404</td></tr>
 *   <tr><td>Duplicate, stale {@code version}, invalid state transition, concurrent update</td><td>409</td></tr>
 *   <tr><td>Body refers to a resource that does not exist</td><td>422</td></tr>
 *   <tr><td>Database unavailable</td><td>503</td></tr>
 * </table>
 *
 * <p>No response contains a submitted value or database error text: messages are fixed, and constraint violations
 * are translated by {@link DataIntegrityViolationTranslator}. Authorization failures are not handled here: they
 * propagate to Spring Security, which answers 401/403 through the problem-detail handlers in {@code security}.
 *
 * <p>The translator is created here instead of injected so that this advice has no dependencies and can be picked
 * up by any {@code @WebMvcTest} slice.
 */
@RestControllerAdvice(annotations = ManagementApi.class)
public class ManagementExceptionHandler extends ResponseEntityExceptionHandler {

    static final String VALIDATION_FAILED = "Request validation failed";

    private static final Logger log = LoggerFactory.getLogger(ManagementExceptionHandler.class);

    private final DataIntegrityViolationTranslator translator = new DataIntegrityViolationTranslator();

    @ExceptionHandler(ResourceNotFoundException.class)
    ProblemDetail notFound(ResourceNotFoundException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, ex.getMessage());
    }

    @ExceptionHandler(ConflictException.class)
    ProblemDetail conflict(ConflictException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, ex.getMessage());
    }

    @ExceptionHandler(FieldErrorException.class)
    ProblemDetail fieldError(FieldErrorException ex) {
        String detail = ex.getStatus() == HttpStatus.BAD_REQUEST ? VALIDATION_FAILED : ex.getMessage();
        return withErrors(ProblemDetail.forStatusAndDetail(ex.getStatus(), detail),
                List.of(error(ex.getField(), ex.getMessage())));
    }

    /** The database rejected a write: translate the constraint name into a safe, field-specific message. */
    @ExceptionHandler(DataIntegrityViolationException.class)
    ProblemDetail dataIntegrity(DataIntegrityViolationException ex) {
        DataConstraintViolationException violation = translator.translate(ex);
        HttpStatus status = switch (violation.getType()) {
            case UNIQUE -> HttpStatus.CONFLICT;
            case FOREIGN_KEY -> HttpStatus.UNPROCESSABLE_CONTENT;
            default -> HttpStatus.BAD_REQUEST;
        };
        if (violation.getConstraint().isEmpty()) {
            log.warn("Unmapped database constraint violation: type={}, constraint={}",
                    violation.getType(), violation.getConstraintName());
        }
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, violation.getMessage());
        violation.getConstraint().map(DatabaseConstraint::field)
                .ifPresent(field -> withErrors(problem, List.of(error(field, violation.getMessage()))));
        return problem;
    }

    /** JPA {@code @Version} check failed at flush: another transaction committed a change first. */
    @ExceptionHandler(OptimisticLockingFailureException.class)
    ProblemDetail concurrentUpdate(OptimisticLockingFailureException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, OptimisticVersion.STALE_MESSAGE);
    }

    /** Entity-level Bean Validation at flush (a safety net behind DTO validation). */
    @ExceptionHandler(jakarta.validation.ConstraintViolationException.class)
    ProblemDetail entityValidation(jakarta.validation.ConstraintViolationException ex) {
        List<Map<String, String>> errors = ex.getConstraintViolations().stream()
                .map(violation -> error(violation.getPropertyPath().toString(), violation.getMessage()))
                .toList();
        return withErrors(ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, VALIDATION_FAILED), errors);
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, CannotCreateTransactionException.class,
            TransientDataAccessException.class})
    ProblemDetail databaseUnavailable(Exception ex) {
        log.warn("Management request failed because the database is unavailable: {}", ex.getClass().getSimpleName());
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                "The service is temporarily unavailable. Try again later.");
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        List<Map<String, String>> errors = new ArrayList<>();
        for (FieldError fieldError : ex.getBindingResult().getFieldErrors()) {
            errors.add(error(fieldError.getField(), String.valueOf(fieldError.getDefaultMessage())));
        }
        ex.getBindingResult().getGlobalErrors().forEach(global ->
                errors.add(error(global.getObjectName(), String.valueOf(global.getDefaultMessage()))));
        return badRequest(errors, headers);
    }

    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(HandlerMethodValidationException ex,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        List<Map<String, String>> errors = new ArrayList<>();
        ex.getParameterValidationResults().forEach(result -> {
            String name = result.getMethodParameter().getParameterName();
            result.getResolvableErrors().forEach(error ->
                    errors.add(error(String.valueOf(name), String.valueOf(error.getDefaultMessage()))));
        });
        return badRequest(errors, headers);
    }

    /** A path or query value of the wrong type, for example a malformed UUID. The value is not echoed. */
    @Override
    protected ResponseEntity<Object> handleTypeMismatch(TypeMismatchException ex, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {
        String name = ex instanceof MethodArgumentTypeMismatchException mismatch ? mismatch.getName()
                : String.valueOf(ex.getPropertyName());
        return badRequest(List.of(error(name, "has an invalid value")), headers);
    }

    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(HttpMessageNotReadableException ex,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
                "The request body is missing or is not valid JSON for this operation");
        return ResponseEntity.badRequest().headers(headers).body(problem);
    }

    private static ResponseEntity<Object> badRequest(List<Map<String, String>> errors, HttpHeaders headers) {
        ProblemDetail problem = withErrors(ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, VALIDATION_FAILED),
                errors);
        return ResponseEntity.badRequest().headers(headers).body(problem);
    }

    private static ProblemDetail withErrors(ProblemDetail problem, List<Map<String, String>> errors) {
        problem.setProperty("errors", errors);
        return problem;
    }

    private static Map<String, String> error(String field, String message) {
        return Map.of("field", field, "message", message);
    }
}
