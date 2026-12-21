package com.marketplace.config;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.filter.ForwardedHeaderFilter;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins the wire-level mechanism the production forwarded-header strategy
 * activates ({@code server.request.header.forwarded.strategy=framework} —
 * the Boot 4.2 unified key; profile gate: {@code ForwardHeadersProdConfigTest}).
 *
 * <p>Spring Boot {@code ServletWebServerConfiguration#forwardedHeaderFilter}
 * registers exactly this filter class for REQUEST/ASYNC/ERROR dispatches at
 * {@code Ordered.HIGHEST_PRECEDENCE} — ahead of every security filter chain —
 * when the property equals {@code framework} (cached source:
 * {@code scripts/prod-design-docs/src-verify/}). Measured on the 2026-12-20
 * Boot 4.2.1 platform wave (spring-boot-web-server 4.2.1 bytecode): the
 * registration now uses the explicit {@code ForwardedHeaderFilter(boolean)}
 * constructor — the no-arg constructor was deprecated for removal in
 * spring-web 7.1 (security-driven: the application must declare which
 * forwarded-header style it expects instead of accepting both) — driven by
 * {@code ServerProperties.Request.Header.Forwarded.naming} whose default is
 * {@code ForwardedRequestHeaders.Naming.X_FORWARDED}; so the filter Boot
 * registers by default is {@code new ForwardedHeaderFilter(false)}, exactly
 * what this test pins. Verified against the spring-web 7.1.1 source of
 * {@link ForwardedHeaderFilter}:</p>
 * <ul>
 * <li>{@code ForwardedHeaderExtractingRequest.getScheme()/getServerName()/
 * getServerPort()} come from the forwarded headers; a missing port defaults
 * to 443 (secure) / 80 (insecure) — so the fix holds even for proxies that
 * do not send {@code X-Forwarded-Port}.</li>
 * <li>{@code ForwardedHeaderExtractingRequest extends
 * ForwardedHeaderRemovingRequest}: forwarded headers are consumed and hidden
 * from the application afterwards.</li>
 * </ul>
 *
 * <p>Unit level (no Spring context), mirroring
 * {@code JwkSourceProdHardeningTest}.</p>
 */
class ForwardedHeaderFilterBehaviorTest {

    // ForwardedHeaderFilter(false) = the X-Forwarded-* alternative headers,
    // the same explicit style Boot 4.2.1's default (Naming.X_FORWARDED)
    // registers — the no-arg constructor is deprecated for removal in 7.1.
    private final ForwardedHeaderFilter filter = new ForwardedHeaderFilter(false);

    @Test
    void honorsForwardedProtoHostAndPortFromTrustedProxy() throws Exception {
        MockHttpServletRequest request = requestFromProxy();
        request.addHeader("X-Forwarded-Proto", "https");
        request.addHeader("X-Forwarded-Host", "marketplace.example.org");
        request.addHeader("X-Forwarded-Port", "443");

        HttpServletRequest downstream = filterAndCapture(request);

        assertThat(downstream.getScheme()).isEqualTo("https");
        assertThat(downstream.isSecure()).isTrue();
        assertThat(downstream.getServerName()).isEqualTo("marketplace.example.org");
        assertThat(downstream.getServerPort()).isEqualTo(443);
        // consumed, not re-exposed to the application
        assertThat(downstream.getHeader("X-Forwarded-Proto")).isNull();
        assertThat(downstream.getHeader("X-Forwarded-Host")).isNull();
        assertThat(downstream.getHeader("X-Forwarded-Port")).isNull();
    }

    @Test
    void defaultsPortToSchemeWhenProxyOmitsForwardedPort() throws Exception {
        // Proxies are not required to send X-Forwarded-Port; the filter must
        // still correct the port (443 for https) so request-derived absolute
        // URLs do not carry the internal container port.
        MockHttpServletRequest request = requestFromProxy();
        request.addHeader("X-Forwarded-Proto", "https");
        request.addHeader("X-Forwarded-Host", "marketplace.example.org");

        HttpServletRequest downstream = filterAndCapture(request);

        assertThat(downstream.getScheme()).isEqualTo("https");
        assertThat(downstream.getServerPort()).isEqualTo(443);
    }

    @Test
    void leavesRequestUntouchedWithoutForwardedHeaders() throws Exception {
        MockHttpServletRequest request = requestFromProxy();

        HttpServletRequest downstream = filterAndCapture(request);

        assertThat(downstream.getScheme()).isEqualTo("http");
        assertThat(downstream.getServerName()).isEqualTo("10.10.10.10");
        assertThat(downstream.getServerPort()).isEqualTo(8080);
    }

    @Test
    void standardForwardedHeaderAloneIsNotHonoredByTheXForwardedStyleFilter() throws Exception {
        // The Boot 4.2 platform wave narrows the contract DELIBERATELY to
        // X-Forwarded-* (the de-facto style the Railway proxy sends).
        // Spring Framework 7.1 requires choosing one style — the
        // dual-acceptance no-arg constructor is deprecated for removal —
        // and Tomcat "supports neither rfc-7239 nor use-prefix" (Boot 4.2
        // release notes), so an RFC 7239-only proxy was never a posture
        // this Tomcat deployment could hold anyway. A standard "Forwarded"
        // header alone must therefore leave the request untouched: this
        // pins the narrowed contract as executable documentation (the 4.1
        // doc comment used to promise RFC 7239 support the framework no
        // longer accepts).
        MockHttpServletRequest request = requestFromProxy();
        request.addHeader("Forwarded", "for=203.0.113.7;proto=https;host=marketplace.example.org:443");

        HttpServletRequest downstream = filterAndCapture(request);

        assertThat(downstream.getScheme()).isEqualTo("http");
        assertThat(downstream.isSecure()).isFalse();
        assertThat(downstream.getServerName()).isEqualTo("10.10.10.10");
        assertThat(downstream.getServerPort()).isEqualTo(8080);
    }

    @Test
    void forwardedPrefixStaysInertByDefault() throws Exception {
        // Measured history (full-review round 5, 2026-12-21): the
        // Framework no-arg constructor ForwardedHeaderFilter() keeps the
        // HISTORICAL default ON — useForwardedPrefix = 1 — in both the
        // 7.0.10 (Boot 4.1.2) and 7.1.1 (Boot 4.2.1) bytecodes (iconst_1
        // putfield). Boot 4.1.2 behind FRAMEWORK created the filter via
        // that constructor without disabling it, so prefix handling was
        // effectively ON there. What turns it OFF is the 4.2 unified
        // property model: ServletWebServerConfiguration.forwardedHeaderFilter
        // reads isUsePrefix() from server.request.header.forwarded.use-prefix
        // (default false) and calls setUseForwardedPrefix explicitly
        // (measured on the spring-boot-web-server-4.2.1 bytecode). This
        // deployment deliberately keeps it disabled: the app serves from
        // the root and the proxy strips no path prefix, so a proxy sending
        // X-Forwarded-Prefix alongside the X-Forwarded-* identity headers
        // must have the prefix header consumed like the others while the
        // request path keeps its container value — the assertions below
        // pin exactly this new, deliberately-chosen behavior.
        MockHttpServletRequest request = requestFromProxy();
        request.addHeader("X-Forwarded-Proto", "https");
        request.addHeader("X-Forwarded-Host", "marketplace.example.org");
        request.addHeader("X-Forwarded-Prefix", "/edge");

        HttpServletRequest downstream = filterAndCapture(request);

        assertThat(downstream.getScheme()).isEqualTo("https");
        assertThat(downstream.getServerName()).isEqualTo("marketplace.example.org");
        // the prefix was never APPLIED either: the request path keeps its
        // container value (this deployment serves from the root)
        assertThat(downstream.getRequestURI()).isEqualTo("/login");
        assertThat(downstream.getContextPath()).isEmpty();
        // consumed with the rest of the forwarded set, never re-exposed
        assertThat(downstream.getHeader("X-Forwarded-Prefix")).isNull();
    }

    private static MockHttpServletRequest requestFromProxy() {
        // The container-side view before forwarded-header processing: the
        // proxy terminates TLS and rewrites Host, so the raw request is plain
        // HTTP on the internal port.
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/login");
        request.setScheme("http");
        request.setServerName("10.10.10.10");
        request.setServerPort(8080);
        return request;
    }

    private HttpServletRequest filterAndCapture(MockHttpServletRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        return (HttpServletRequest) chain.getRequest();
    }
}
