package com.connectone.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;

/** The gateway must give every request a safe correlation id and forward the same id downstream. */
class CorrelationIdFilterTest {

    private final CorrelationIdFilter filter = new CorrelationIdFilter();

    /** Runs the filter and returns the X-Correlation-Id header the downstream service would receive. */
    private String forwardedId(MockHttpServletRequest request, MockHttpServletResponse response) throws Exception {
        AtomicReference<String> seenDownstream = new AtomicReference<>();
        FilterChain downstream = (req, res) -> seenDownstream.set(((HttpServletRequest) req).getHeader(CorrelationIdFilter.HEADER));
        filter.doFilter(request, response, downstream);
        return seenDownstream.get();
    }

    @Test
    void keepsAWellFormedIdSentByTheClient() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/recharge-plans");
        request.addHeader(CorrelationIdFilter.HEADER, "client-trace-12345");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThat(forwardedId(request, response)).isEqualTo("client-trace-12345");
        assertThat(response.getHeader(CorrelationIdFilter.HEADER)).isEqualTo("client-trace-12345");
    }

    @Test
    void replacesAMissingOrUnsafeIdWithAFreshOne() throws Exception {
        MockHttpServletRequest unsafe = new MockHttpServletRequest("GET", "/api/v1/recharge-plans");
        unsafe.addHeader(CorrelationIdFilter.HEADER, "bad id\r\ninjected-log-line");
        MockHttpServletResponse response = new MockHttpServletResponse();

        String forwarded = forwardedId(unsafe, response);

        assertThat(forwarded).isNotEqualTo("bad id\r\ninjected-log-line").matches("[0-9a-f-]{36}");
        assertThat(response.getHeader(CorrelationIdFilter.HEADER)).isEqualTo(forwarded);
        assertThat(forwardedId(new MockHttpServletRequest("GET", "/api/v1/x"), new MockHttpServletResponse())).matches("[0-9a-f-]{36}");
    }
}
