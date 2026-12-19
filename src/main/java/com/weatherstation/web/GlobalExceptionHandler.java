package com.weatherstation.web;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.beans.TypeMismatchException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.time.DateTimeException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Maps every failure to RFC 7807 {@code application/problem+json}. No response carries a stack
 * trace, SQL or an internal type name: those tell an attacker the stack and schema and tell a
 * client nothing it can act on. Detail goes to the log, tied to the response by a correlation id.
 */
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException ex, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {

        ProblemDetail problem = ProblemDetail.forStatus(HttpStatus.BAD_REQUEST);
        problem.setTitle("Validation failed");
        problem.setDetail("The request body failed validation.");

        Map<String, String> fieldErrors = new LinkedHashMap<>();
        ex.getBindingResult().getFieldErrors().forEach(error ->
                fieldErrors.putIfAbsent(error.getField(), error.getDefaultMessage()));
        ex.getBindingResult().getGlobalErrors().forEach(error ->
                fieldErrors.putIfAbsent(error.getObjectName(), error.getDefaultMessage()));
        problem.setProperty("errors", fieldErrors);

        return ResponseEntity.badRequest().body(problem);
    }

    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(
            HttpMessageNotReadableException ex, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {

        // The cap fires inside the parser, so the converter has rewrapped it as a malformed
        // body. Without this an oversized body is a 400 blaming JSON that was never read.
        RequestBodyTooLargeException tooLarge = unwrapTooLarge(ex);
        if (tooLarge != null) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                    .body(bodyTooLarge(tooLarge));
        }

        ProblemDetail problem = ProblemDetail.forStatus(HttpStatus.BAD_REQUEST);
        problem.setTitle("Malformed request body");
        problem.setDetail(describe(ex));
        return ResponseEntity.badRequest().body(problem);
    }

    /** Parser failures, reworded: Jackson's own text carries type names and internal paths. */
    private String describe(HttpMessageNotReadableException ex) {
        Throwable cause = ex.getMostSpecificCause();

        if (cause instanceof JsonParseException parseFailure) {
            String message = String.valueOf(parseFailure.getOriginalMessage());
            if (message.contains("Duplicate field")) {
                return "The request body repeats a JSON key. A bundle must not list the same "
                        + "metric twice, because the two values contradict each other and "
                        + "silently keeping one would discard a real reading.";
            }
            return "The request body is not valid JSON.";
        }
        if (cause instanceof DateTimeException) {
            return "A timestamp is not a valid ISO-8601 instant. Supply an explicit offset, "
                    + "for example 2026-12-18T10:05:00Z.";
        }
        if (cause instanceof InvalidFormatException invalidFormat) {
            return "Field '" + pathOf(invalidFormat) + "' has a value of the wrong type.";
        }
        if (cause instanceof MismatchedInputException mismatched) {
            return "Field '" + pathOf(mismatched) + "' is missing or of the wrong type.";
        }
        return "The request body could not be read.";
    }

    private String pathOf(MismatchedInputException ex) {
        String path = ex.getPath().stream()
                .map(reference -> reference.getFieldName() != null
                        ? reference.getFieldName()
                        : "[" + reference.getIndex() + "]")
                .collect(Collectors.joining("."));
        return path.isBlank() ? "(root)" : path;
    }

    /** {@code getMostSpecificCause} is not enough: mid-array, Jackson's own exception is innermost. */
    private RequestBodyTooLargeException unwrapTooLarge(Throwable ex) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof RequestBodyTooLargeException tooLarge) {
                return tooLarge;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return null;
    }

    private ProblemDetail bodyTooLarge(RequestBodyTooLargeException ex) {
        ProblemDetail problem = ProblemDetail.forStatus(HttpStatus.PAYLOAD_TOO_LARGE);
        problem.setTitle("Payload Too Large");
        problem.setDetail(("Request body exceeds the maximum of %d bytes. The request did not "
                + "declare a Content-Length, so it was rejected part-way through and its full "
                + "size is unknown. Split the backfill and resubmit; ingestion is idempotent, "
                + "so resending bundles already stored is safe.")
                .formatted(ex.limit()));
        problem.setProperty("limit", ex.limit());
        return problem;
    }

    /**
     * The cap when it arrives unwrapped. Spring rewraps a parse-time failure but passes a bare
     * {@code IOException} from its empty-body probe, so both routes are handled.
     */
    @ExceptionHandler(RequestBodyTooLargeException.class)
    public ResponseEntity<ProblemDetail> handleBodyTooLarge(RequestBodyTooLargeException ex) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(bodyTooLarge(ex));
    }

    /**
     * A query parameter of the wrong type. Overridden because the default says what failed but
     * not what would work. The value is named, not echoed: it is caller-controlled.
     */
    @Override
    protected ResponseEntity<Object> handleTypeMismatch(
            TypeMismatchException ex, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {

        String parameter = ex instanceof MethodArgumentTypeMismatchException mismatch
                ? mismatch.getName()
                : "(unknown)";

        ProblemDetail problem = ProblemDetail.forStatus(HttpStatus.BAD_REQUEST);
        problem.setTitle("Invalid parameter");
        problem.setDetail(Instant.class.equals(ex.getRequiredType())
                ? ("Parameter '%s' is not a valid ISO-8601 instant. Supply an explicit offset, "
                        + "for example 2026-12-18T10:05:00Z. A timestamp with no offset is "
                        + "refused rather than assumed to be UTC.").formatted(parameter)
                : "Parameter '%s' has a value of the wrong type.".formatted(parameter));
        problem.setProperty("parameter", parameter);
        return ResponseEntity.badRequest().body(problem);
    }

    /** A query we will not answer. The detail is specific: too long, outside retention and
     *  reversed dates need three different fixes, and a bare "bad request" distinguishes none. */
    @ExceptionHandler(InvalidQueryException.class)
    public ProblemDetail handleInvalidQuery(InvalidQueryException ex) {
        ProblemDetail problem = ProblemDetail.forStatus(HttpStatus.BAD_REQUEST);
        problem.setTitle(ex.title());
        problem.setDetail(ex.getMessage());
        return problem;
    }

    /** Unknown sensors: 404, never an empty 200. See {@link UnknownSensorException}. */
    @ExceptionHandler(UnknownSensorException.class)
    public ProblemDetail handleUnknownSensor(UnknownSensorException ex) {
        ProblemDetail problem = ProblemDetail.forStatus(HttpStatus.NOT_FOUND);
        problem.setTitle("Unknown sensor");
        problem.setDetail(("%d of the requested sensor ids are not registered. An empty result "
                + "set is not returned for these, because it would be indistinguishable from the "
                + "sensors having reported nothing.")
                .formatted(ex.unknownSensorIds().size()));
        problem.setProperty("unknownSensorIds", ex.unknownSensorIds());
        return problem;
    }

    @ExceptionHandler(BatchTooLargeException.class)
    public ProblemDetail handleBatchTooLarge(BatchTooLargeException ex) {
        ProblemDetail problem = ProblemDetail.forStatus(HttpStatus.PAYLOAD_TOO_LARGE);
        problem.setTitle("Batch too large");
        problem.setDetail(("This batch contains %d bundles; the maximum is %d. "
                + "Split the backfill and resubmit. Ingestion is idempotent, so resending "
                + "bundles already stored is safe.")
                .formatted(ex.submitted(), ex.limit()));
        problem.setProperty("submitted", ex.submitted());
        problem.setProperty("limit", ex.limit());
        return problem;
    }

    /** Catch-all: anything here is a bug. The caller gets an id to quote, the log gets the cause. */
    @ExceptionHandler(Exception.class)
    public ProblemDetail handleUnexpected(Exception ex) {
        String correlationId = UUID.randomUUID().toString();
        log.error("Unhandled exception [correlationId={}]", correlationId, ex);

        ProblemDetail problem = ProblemDetail.forStatus(HttpStatus.INTERNAL_SERVER_ERROR);
        problem.setTitle("Internal server error");
        problem.setDetail("The request could not be processed. "
                + "Quote the correlation id when reporting this.");
        problem.setProperty("correlationId", correlationId);
        return problem;
    }
}
