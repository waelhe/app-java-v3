package com.marketplace.app.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Restores the client address supplied by Railway's trusted public edge.
 *
 * <p>Railway documents {@code X-Real-IP} as the request header identifying the
 * client's remote IP. This filter is active only in the production profile,
 * after Spring's {@code ForwardedHeaderFilter}, and accepts only a single
 * syntactically valid IPv4 or IPv6 literal. Missing or malformed values fall
 * back to the socket peer rather than trusting an arbitrary string.</p>
 *
 * <p>The resolved address is exposed through {@link HttpServletRequest#getRemoteAddr()}
 * so controller-level source rate limiters use the same client identity across
 * all listing IDs. The production edge remains the trust boundary for this
 * header; untrusted forwarded headers must be stripped at that edge.</p>
 */
@Component
@Profile("prod")
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class RailwayClientIpFilter extends OncePerRequestFilter {

    private static final String RAILWAY_CLIENT_IP_HEADER = "X-Real-IP";

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String clientIp = parseIpLiteral(request.getHeader(RAILWAY_CLIENT_IP_HEADER));
        if (clientIp == null) {
            filterChain.doFilter(request, response);
            return;
        }

        HttpServletRequest wrapped = new HttpServletRequestWrapper(request) {
            @Override
            public String getRemoteAddr() {
                return clientIp;
            }

            @Override
            public String getRemoteHost() {
                return clientIp;
            }
        };
        filterChain.doFilter(wrapped, response);
    }

    static String parseIpLiteral(String candidate) {
        if (candidate == null || candidate.isBlank()
                || candidate.indexOf(',') >= 0
                || !candidate.matches("[0-9a-fA-F:.]+")
                || (!candidate.contains(".") && !candidate.contains(":"))) {
            return null;
        }

        if (candidate.contains(".")) {
            String[] octets = candidate.split("\\.", -1);
            if (octets.length != 4) {
                return null;
            }
            for (String octet : octets) {
                if (octet.isEmpty() || (octet.length() > 1 && octet.charAt(0) == '0')) {
                    return null;
                }
                try {
                    int value = Integer.parseInt(octet);
                    if (value < 0 || value > 255) {
                        return null;
                    }
                } catch (NumberFormatException ex) {
                    return null;
                }
            }
        }

        try {
            return InetAddress.getByName(candidate).getHostAddress();
        } catch (UnknownHostException ex) {
            return null;
        }
    }
}
