package com.walletcore.api.idempotency;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.util.ContentCachingResponseWrapper;

import com.walletcore.idempotency.application.IdempotentRequests;
import com.walletcore.idempotency.domain.StoredResponse;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
class IdempotencyFilter extends OncePerRequestFilter {

    private static final String HEADER = "Idempotency-Key";
    private static final Pattern ACCEPTED_KEY = Pattern.compile("[\\x21-\\x7E]{1,255}");
    private static final int BODY_LIMIT_BYTES = 16_384;

    private final IdempotentRequests idempotentRequests;
    private final HandlerExceptionResolver problems;

    IdempotencyFilter(IdempotentRequests idempotentRequests,
            @Qualifier("handlerExceptionResolver") HandlerExceptionResolver problems) {
        this.idempotentRequests = idempotentRequests;
        this.problems = problems;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equals(request.getMethod());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Map<String, List<String>> headersBeforeChain = headersOf(response);
        try {
            String key = validKey(request.getHeader(HEADER));
            byte[] body = boundedBody(request);
            ContentCachingResponseWrapper captured = new ContentCachingResponseWrapper(response);
            AtomicBoolean firstAttemptRan = new AtomicBoolean();
            StoredResponse result = idempotentRequests.run(key, requestHash(request, body), () -> {
                firstAttemptRan.set(true);
                runChain(chain, new CachedBodyRequest(request, body), captured);
                return new StoredResponse(captured.getStatus(),
                        new String(captured.getContentAsByteArray(), StandardCharsets.UTF_8));
            });
            if (firstAttemptRan.get()) {
                captured.copyBodyToResponse();
            } else {
                replay(response, result);
            }
        } catch (RuntimeException exception) {
            if (!response.isCommitted()) {
                response.reset();
                headersBeforeChain.forEach((name, values) -> values.forEach(value -> response.addHeader(name, value)));
            }
            if (problems.resolveException(request, response, null, exception) == null) {
                throw exception;
            }
        }
    }

    private static void runChain(FilterChain chain, CachedBodyRequest request, ContentCachingResponseWrapper response) {
        try {
            chain.doFilter(request, response);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        } catch (ServletException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static Map<String, List<String>> headersOf(HttpServletResponse response) {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        for (String name : response.getHeaderNames()) {
            headers.put(name, List.copyOf(response.getHeaders(name)));
        }
        return headers;
    }

    private static String validKey(String header) {
        if (header == null || !ACCEPTED_KEY.matcher(header).matches()) {
            throw new InvalidIdempotencyKeyException();
        }
        return header;
    }

    private static byte[] boundedBody(HttpServletRequest request) throws IOException {
        if (request.getContentLengthLong() > BODY_LIMIT_BYTES) {
            throw new RequestTooLargeException();
        }
        byte[] body = request.getInputStream().readNBytes(BODY_LIMIT_BYTES + 1);
        if (body.length > BODY_LIMIT_BYTES) {
            throw new RequestTooLargeException();
        }
        return body;
    }

    private static byte[] requestHash(HttpServletRequest request, byte[] body) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update((request.getMethod() + "\n" + request.getRequestURI() + "\n"
                    + Objects.toString(request.getQueryString(), "") + "\n").getBytes(StandardCharsets.UTF_8));
            digest.update(body);
            return digest.digest();
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static void replay(HttpServletResponse response, StoredResponse stored) throws IOException {
        response.setStatus(stored.status());
        response.setContentType("application/json");
        response.getOutputStream().write(stored.body().getBytes(StandardCharsets.UTF_8));
    }
}
