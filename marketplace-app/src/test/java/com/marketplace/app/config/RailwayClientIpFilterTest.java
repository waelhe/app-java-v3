package com.marketplace.app.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class RailwayClientIpFilterTest {

    private final RailwayClientIpFilter filter = new RailwayClientIpFilter();

    @Test
    void usesRailwayRealIpHeaderForTheControllerRemoteAddress() throws Exception {
        MockHttpServletRequest request = requestFromRailwayProxy();
        request.addHeader("X-Real-IP", "203.0.113.45");

        HttpServletRequest downstream = filterAndCapture(request);

        assertThat(downstream.getRemoteAddr()).isEqualTo("203.0.113.45");
        assertThat(downstream.getRemoteHost()).isEqualTo("203.0.113.45");
    }

    @Test
    void fallsBackToSocketPeerWhenRealIpIsMissing() throws Exception {
        MockHttpServletRequest request = requestFromRailwayProxy();

        HttpServletRequest downstream = filterAndCapture(request);

        assertThat(downstream.getRemoteAddr()).isEqualTo("10.10.10.10");
    }

    @Test
    void rejectsCommaSeparatedOrMalformedRealIpValues() throws Exception {
        for (String value : new String[] {"203.0.113.45, 198.51.100.9", "attacker.example", "192.0.2.999"}) {
            MockHttpServletRequest request = requestFromRailwayProxy();
            request.addHeader("X-Real-IP", value);

            HttpServletRequest downstream = filterAndCapture(request);

            assertThat(downstream.getRemoteAddr()).isEqualTo("10.10.10.10");
        }
    }

    @Test
    void acceptsIpv6ClientAddress() throws Exception {
        MockHttpServletRequest request = requestFromRailwayProxy();
        request.addHeader("X-Real-IP", "2001:db8::5");

        HttpServletRequest downstream = filterAndCapture(request);

        assertThat(downstream.getRemoteAddr()).isEqualTo("2001:db8:0:0:0:0:0:5");
    }

    private static MockHttpServletRequest requestFromRailwayProxy() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/ads/listings/1/clicks");
        request.setRemoteAddr("10.10.10.10");
        return request;
    }

    private HttpServletRequest filterAndCapture(MockHttpServletRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        return (HttpServletRequest) chain.getRequest();
    }
}
