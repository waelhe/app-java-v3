package com.marketplace.app.config;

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

    @Test
    void acceptsIpv4MappedIpv6Address() throws Exception {
        // The F-005 review's CodeRabbit round: "::ffff:203.0.113.45" carries a
        // dot (which used to enter the IPv4 octet parser, whose hex-segment
        // parse failed and silently DISCARDED the client's true address) but
        // is a valid IPv6 literal — the colon now routes it to InetAddress,
        // which normalizes it.
        MockHttpServletRequest request = requestFromRailwayProxy();
        request.addHeader("X-Real-IP", "::ffff:203.0.113.45");

        HttpServletRequest downstream = filterAndCapture(request);

        assertThat(downstream.getRemoteAddr()).isEqualTo("203.0.113.45");
    }

    @Test
    void acceptsIpv6AddressWithEmbeddedIpv4() throws Exception {
        // The second case from the same finding: "2001:db8::203.0.113.45"
        // is a valid IPv6 literal carrying an embedded IPv4 tail — the
        // colon routes it to InetAddress, never the octet parser.
        MockHttpServletRequest request = requestFromRailwayProxy();
        request.addHeader("X-Real-IP", "2001:db8::203.0.113.45");

        HttpServletRequest downstream = filterAndCapture(request);

        assertThat(downstream.getRemoteAddr()).isEqualTo("2001:db8:0:0:0:0:cb00:712d");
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
