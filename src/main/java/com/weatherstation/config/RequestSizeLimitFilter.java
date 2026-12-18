package com.weatherstation.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Rejects oversized request bodies before the JSON parser sees them.
 *
 * <p>The batch cap limits how many <em>bundles</em> are processed, but it is enforced after
 * Jackson has already built the whole list in memory. Without a byte limit, a 50 MB array would
 * be fully materialised before anything checked how long it was — so the cap alone does not
 * protect the heap. Tomcat's own {@code maxPostSize} does not help here: it applies to
 * form-encoded bodies, not {@code application/json}.
 *
 * <p>Known gap: a chunked request sends no {@code Content-Length}, so this check cannot fire
 * for one. Closing that needs a counting wrapper around the input stream. Recorded as F-08
 * rather than left as an unstated assumption.
 */
@Component
@Order(1)
public class RequestSizeLimitFilter extends OncePerRequestFilter {

    private final long maxRequestBytes;

    public RequestSizeLimitFilter(WeatherProperties properties) {
        this.maxRequestBytes = properties.ingest().maxRequestBytes();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        long declared = request.getContentLengthLong();
        if (declared > maxRequestBytes) {
            response.setStatus(HttpStatus.PAYLOAD_TOO_LARGE);
            response.setContentType("application/problem+json");
            response.getWriter().write("""
                    {"type":"about:blank","title":"Payload Too Large","status":413,\
                    "detail":"Request body of %d bytes exceeds the maximum of %d bytes."}\
                    """.formatted(declared, maxRequestBytes));
            return;
        }
        chain.doFilter(request, response);
    }

    private static final class HttpStatus {
        static final int PAYLOAD_TOO_LARGE = 413;
    }
}
