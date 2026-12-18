package com.weatherstation.web;

import com.weatherstation.config.WeatherProperties;
import com.weatherstation.service.IngestionService;
import com.weatherstation.web.dto.BatchReadingRequest;
import com.weatherstation.web.dto.IngestResponse;
import com.weatherstation.web.dto.ReadingBundleRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping(value = "/api/v1/readings", consumes = MediaType.APPLICATION_JSON_VALUE)
public class ReadingIngestController {

    private final IngestionService ingestionService;
    private final WeatherProperties properties;

    public ReadingIngestController(IngestionService ingestionService, WeatherProperties properties) {
        this.ingestionService = ingestionService;
        this.properties = properties;
    }

    /** A live reading from a station: one sensor, one instant, one or more metrics. */
    @PostMapping
    public ResponseEntity<IngestResponse> ingestOne(@Valid @RequestBody ReadingBundleRequest request) {
        return respond(ingestionService.ingest(List.of(request)));
    }

    /** A backfill from a station that was offline and cached its readings. */
    @PostMapping("/batch")
    public ResponseEntity<IngestResponse> ingestBatch(@Valid @RequestBody BatchReadingRequest request) {
        int limit = properties.ingest().maxBatchSize();
        if (request.readings().size() > limit) {
            throw new BatchTooLargeException(request.readings().size(), limit);
        }
        return respond(ingestionService.ingest(request.readings()));
    }

    /**
     * Status is derived from what actually happened, so a client can branch on the code alone:
     *
     * <ul>
     *   <li><b>400</b> nothing was usable — the whole request was bad input</li>
     *   <li><b>207</b> partly stored, partly refused; {@code rejected} says which and why. A
     *       single bad reading in a 500-item backfill must not discard the other 499, and the
     *       status has to make that visible rather than reporting a flat success</li>
     *   <li><b>201</b> everything accepted, something new was created</li>
     *   <li><b>200</b> everything accepted, all of it already held — an idempotent replay</li>
     * </ul>
     *
     * <p><b>The 400 here is deliberately not {@code application/problem+json}</b>, and it is the
     * one error in the service that is not. A rejected ingestion is not a single problem with the
     * request — it is a per-item report, with an index, a reason and a detail for every bundle or
     * metric refused, and the same body shape whether the outcome was 201, 207 or 400. Forcing it
     * into a {@code ProblemDetail} would either lose that detail or smuggle it into an extension
     * property, and a client would then have to parse two shapes depending on how many items
     * happened to fail. The cost is an inconsistency with every other error path, which is called
     * out here and in the README rather than left for a client to discover by branching on
     * content type (DEC-030).
     */
    private ResponseEntity<IngestResponse> respond(IngestResponse response) {
        boolean nothingStored = response.accepted() == 0 && response.duplicatesIgnored() == 0;
        if (response.rejectedCount() > 0 && nothingStored) {
            return ResponseEntity.badRequest().body(response);
        }
        if (response.rejectedCount() > 0) {
            return ResponseEntity.status(HttpStatus.MULTI_STATUS).body(response);
        }
        if (response.accepted() > 0) {
            return ResponseEntity.status(HttpStatus.CREATED).body(response);
        }
        return ResponseEntity.ok(response);
    }
}
