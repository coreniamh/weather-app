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
 * <p>Two layers, because one is not enough:
 *
 * <ol>
 *   <li><b>Declared length.</b> A client that sends an honest {@code Content-Length} is refused
 *       without a single body byte being read, and can be told its exact size.
 *   <li><b>Counted length.</b> A chunked request declares no length at all, and a hostile one
 *       may declare a false one, so the body is also wrapped in a counting stream that fails on
 *       the read that crosses the limit. This is the layer that actually enforces the cap; the
 *       first is an optimisation that makes the common case cheap and the error message precise.
 * </ol>
 *
 * <p>The first layer alone was the state of this filter through M2, recorded as the known gap
 * F-08. It is worth being explicit about why that gap mattered: the check <em>read</em> as a
 * byte cap, which is the kind of guard nobody revisits, while a client that simply omitted a
 * header bypassed it entirely.
 */
@Component
@Order(1)
public class RequestSizeLimitFilter extends OncePerRequestFilter {

    private static final int PAYLOAD_TOO_LARGE = 413;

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
            response.setStatus(PAYLOAD_TOO_LARGE);
            response.setContentType("application/problem+json");
            response.getWriter().write("""
                    {"type":"about:blank","title":"Payload Too Large","status":413,\
                    "detail":"Request body of %d bytes exceeds the maximum of %d bytes."}\
                    """.formatted(declared, maxRequestBytes));
            return;
        }
        chain.doFilter(new SizeLimitedRequestWrapper(request, maxRequestBytes), response);
    }
}
