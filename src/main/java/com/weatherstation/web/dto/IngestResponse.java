package com.weatherstation.web.dto;

import java.util.List;

/**
 * The outcome of an ingestion request.
 *
 * <p>{@code duplicatesIgnored} is separate from {@code accepted}, not folded in or treated as an
 * error: a client resuming a backfill needs to tell "you already had this" from "I stored this".
 *
 * <p>{@code rejectedCount} is authoritative; {@code rejected} may be shorter. A broken feed can
 * produce thousands of identical rejections, and echoing them all turns a small request into a
 * large response. The full detail is in the log either way.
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
