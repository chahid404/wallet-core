package com.walletcore.api.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;

import com.walletcore.idempotency.application.IdempotentRequests;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;

class IdempotencyFilterTest {

    private static final int LIMIT_PLUS_ONE = 16_385;

    @Test
    void aBodyWithoutContentLengthIsNeverReadBeyondTheLimit() throws Exception {
        IdempotentRequests idempotentRequests = mock(IdempotentRequests.class);
        AtomicReference<Exception> resolved = new AtomicReference<>();
        HandlerExceptionResolver resolver = (request, response, handler, exception) -> {
            resolved.set(exception);
            return new ModelAndView();
        };
        AtomicInteger bytesHandedOut = new AtomicInteger();
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/wallets") {
            @Override
            public long getContentLengthLong() {
                return -1;
            }

            @Override
            public ServletInputStream getInputStream() {
                return endlessStream(bytesHandedOut);
            }
        };
        request.addHeader("Idempotency-Key", "key-1");

        new IdempotencyFilter(idempotentRequests, resolver)
                .doFilter(request, new MockHttpServletResponse(), mock(FilterChain.class));

        assertThat(resolved.get()).isInstanceOf(RequestTooLargeException.class);
        assertThat(bytesHandedOut.get()).isLessThanOrEqualTo(LIMIT_PLUS_ONE);
        verify(idempotentRequests, never()).run(any(), any(), any());
    }

    private static ServletInputStream endlessStream(AtomicInteger bytesHandedOut) {
        return new ServletInputStream() {
            @Override
            public int read() {
                if (bytesHandedOut.incrementAndGet() > LIMIT_PLUS_ONE) {
                    throw new AssertionError("read beyond the limit");
                }
                return 'x';
            }

            @Override
            public boolean isFinished() {
                return false;
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setReadListener(ReadListener listener) {
                throw new UnsupportedOperationException();
            }
        };
    }
}
