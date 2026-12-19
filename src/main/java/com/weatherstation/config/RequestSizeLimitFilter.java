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
 * <p>The batch cap limits how many bundles are processed, but only after Jackson has built the
 * whole list, so it does not protect the heap. Tomcat's {@code maxPostSize} covers form-encoded
 * bodies, not JSON.
 *
 * <p>Two layers. A declared {@code Content-Length} over the cap is refused without reading a
 * byte and can be told its exact size. Every body is then also read through a counting stream
 * that fails on the read crossing the limit — that is the layer doing the enforcing, since a
 * chunked request declares no length and a hostile one may declare a false one.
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
