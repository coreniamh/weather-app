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
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.time.DateTimeException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Every failure leaves as RFC 7807 {@code application/problem+json}.
 *
 * <p>The governing rule: <b>a response never contains a stack trace, SQL, or an internal type
 * name.</b> Those tell an attacker the stack, the schema and the library versions, and tell a
 * legitimate client nothing it can act on. Messages here are written for the caller; the detail
 * needed for diagnosis goes to the log, tied to the response by a correlation id.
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

        ProblemDetail problem = ProblemDetail.forStatus(HttpStatus.BAD_REQUEST);
        problem.setTitle("Malformed request body");
        problem.setDetail(describe(ex));
        return ResponseEntity.badRequest().body(problem);
    }

    /**
     * Translates a parser failure into something the caller can act on, without echoing the
     * parser's own wording — which carries Java type names and internal paths.
     */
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

    /**
     * The catch-all. Anything reaching here is a bug, so the caller is told only that it
     * happened and given an id to quote; the cause goes to the log under the same id.
     */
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
