package com.weatherstation.web.dto;

import java.util.List;

/**
 * The outcome of an ingestion request.
 *
 * <p>{@code duplicatesIgnored} is reported separately from {@code accepted} rather than folded
 * into it or treated as an error. A sensor replaying a cached payload is behaving correctly, and
 * the client needs to tell "you already had this" from "I stored this" — particularly when
 * resuming an interrupted backfill.
 */
public record IngestResponse(
        int accepted,
        int duplicatesIgnored,
        int rejectedCount,
        List<RejectedReading> rejected) {

    public static IngestResponse of(int accepted, int duplicatesIgnored, List<RejectedReading> rejected) {
        return new IngestResponse(accepted, duplicatesIgnored, rejected.size(), rejected);
    }
}
