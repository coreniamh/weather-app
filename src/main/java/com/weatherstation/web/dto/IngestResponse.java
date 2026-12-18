package com.weatherstation.web.dto;

import java.util.List;

/**
 * The outcome of an ingestion request.
 *
 * <p>{@code duplicatesIgnored} is reported separately from {@code accepted} rather than folded
 * into it or treated as an error. A sensor replaying a cached payload is behaving correctly, and
 * the client needs to tell "you already had this" from "I stored this" — particularly when
 * resuming an interrupted backfill.
 *
 * <p><b>{@code rejectedCount} is authoritative; {@code rejected} may be shorter.</b> The list is
 * truncated past a configured limit, because a broken feed can produce thousands of identical
 * rejections and echoing them all turns a small request into a large response (F-18). The count
 * is always the true total, so {@code rejectedCount > rejected.size()} tells a client the
 * examples were truncated — and the full detail is in the log either way.
 */
public record IngestResponse(
        int accepted,
        int duplicatesIgnored,
        int rejectedCount,
        List<RejectedReading> rejected) {

    public static IngestResponse of(int accepted,
                                    int duplicatesIgnored,
                                    List<RejectedReading> rejected,
                                    int maxReported) {
        List<RejectedReading> reported = rejected.size() <= maxReported
                ? List.copyOf(rejected)
                : List.copyOf(rejected.subList(0, maxReported));
        return new IngestResponse(accepted, duplicatesIgnored, rejected.size(), reported);
    }
}
