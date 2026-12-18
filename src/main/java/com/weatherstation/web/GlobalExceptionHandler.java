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

        // The byte cap fires inside the parser, so the converter has already rewrapped it as a
        // "malformed body". Recognising it here is what keeps an oversized body a 413 instead of
        // a 400 that blames the client's JSON for being unreadable when it was never read.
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

    /**
     * Walks the cause chain for the byte cap. {@code getMostSpecificCause} is not enough: when
     * Jackson is mid-array the stream failure can sit under a parse exception of its own, so the
     * most specific cause is Jackson's, not ours.
     */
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
     * The byte cap when it arrives unwrapped. Whether it is rewrapped depends on where in the
     * body the limit was crossed — Spring's converter rewraps a parse-time failure but lets a
     * bare {@code IOException} through from its empty-body probe — so both arrival routes are
     * handled rather than assuming which one fires.
     */
    @ExceptionHandler(RequestBodyTooLargeException.class)
    public ResponseEntity<ProblemDetail> handleBodyTooLarge(RequestBodyTooLargeException ex) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(bodyTooLarge(ex));
    }

    /**
     * A query parameter that could not be converted to its target type.
     *
     * <p>Overridden because the default — "Failed to convert 'from' with value: 'not-a-date'" —
     * says what failed but not what would work, which leaves the caller to guess the format. For
     * an instant it also matters that the offset is required: the same rule as ingestion, for the
     * same reason, since guessing a zone shifts a whole query window.
     *
     * <p>The offending value is named but not echoed. It is attacker-controlled and can be as
     * long as the URL allows, and repeating it adds nothing the caller does not already have.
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

    /**
     * A query the service will not answer. The {@code detail} carries the reason in full, because
     * the alternative — a bare "bad request" — leaves the caller guessing between a span that is
     * too long, a range outside retention and a reversed pair of dates, which need three
     * different fixes.
     */
    @ExceptionHandler(InvalidQueryException.class)
    public ProblemDetail handleInvalidQuery(InvalidQueryException ex) {
        ProblemDetail problem = ProblemDetail.forStatus(HttpStatus.BAD_REQUEST);
        problem.setTitle(ex.title());
        problem.setDetail(ex.getMessage());
        return problem;
    }

    /**
     * A query naming sensors that do not exist: 404, never an empty 200. See
     * {@link UnknownSensorException} for why that distinction is the point.
     */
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
