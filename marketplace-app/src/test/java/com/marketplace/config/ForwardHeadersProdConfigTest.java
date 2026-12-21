package com.marketplace.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Gate test for Phase A (host-neutral readiness) of the adopted client &amp;
 * hosting strategy plan ({@code docs/security/client-hosting-strategy-plan.md}
 * §7): the documented {@code server.forward-headers-strategy} debt
 * (consistency matrix §8, item 10) is closed in the production profile —
 * and only there.
 *
 * <p>Official basis (cached verbatim sources under
 * {@code scripts/prod-design-docs/src-verify/}):
 * <ul>
 * <li>Spring Boot 4.2 release notes, "Forwarded Headers": "Forwarded
 * header configuration properties have been unified beneath
 * {@code server.request.header.forwarded}." and
 * "{@code server.forward-headers-strategy} has been deprecated in
 * favor of {@code server.request.header.forwarded.strategy}. Its values
 * are {@code web-server} (formerly {@code native}), {@code framework},
 * and {@code none}." — plus "Setting both properties will fail
 * startup.", which is why the 2026-12-21 Boot 4.2.1 platform wave
 * migrated the deprecated key away in the same PR rather than leaving
 * it half-set. The X-Forwarded-* naming contract is pinned by
 * {@code ForwardedHeaderFilterBehaviorTest}.</li>
 * <li>Spring Security 7.1.1 reference (features/exploits/http): forwarded
 * headers must only be applied when a <em>trusted</em> edge proxy strips
 * client-supplied values — hence dev/test/base profiles must leave the
 * strategy unset (NONE).</li>
 * <li>{@code TomcatServerProperties#getRedirectContextRoot()} javadoc:
 * "When using SSL terminated at a proxy, this property should be set to
 * false."</li>
 * <li>{@code OAuth2AuthorizationServerProperties} (Boot 4.1.1, prefix
 * {@code spring.security.oauth2.authorizationserver}): the production profile
 * must bind {@code AUTH_SERVER_ISSUER} without a default so the base-profile
 * default ({@code http://localhost:8080}) can never leak into production —
 * the same fail-fast contract as {@code DB_PASSWORD},
 * {@code JWT_KEYSTORE_*} and {@code CORS_ALLOWED_ORIGINS}.</li>
 * </ul>
 *
 * <p>Unit level (no Spring context), mirroring
 * {@code JwkSourceProdHardeningTest}: the yml files are pinned here, while
 * the wire-level mechanism of the activated filter is pinned by
 * {@code ForwardedHeaderFilterBehaviorTest}.</p>
 */
class ForwardHeadersProdConfigTest {

    private final YamlPropertySourceLoader loader = new YamlPropertySourceLoader();

    @Test
    void prodProfileEnablesFrameworkStrategyAndDisablesTomcatContextRootRedirect() throws Exception {
        // Boot 4.2 unified key (the deprecated server.forward-headers-strategy
        // migrated away 2026-12-21; setting both fails startup per the 4.2
        // release notes — hence this also asserts the old key is GONE).
        assertThat(property("application-prod.yml", "server.request.header.forwarded.strategy"))
                .isEqualTo("framework");
        assertThat(property("application-prod.yml", "server.forward-headers-strategy"))
                .as("the deprecated key must be fully migrated away (setting both fails startup)")
                .isNull();
        assertThat(property("application-prod.yml", "server.tomcat.redirect-context-root"))
                .isEqualTo("false");
    }

    @Test
    void nonProdProfilesLeaveStrategyUnsetSoForwardedHeadersAreIgnored() throws Exception {
        // Trust boundary: only prod runs behind a trusted TLS-terminating proxy
        // that strips client-supplied Forwarded / X-Forwarded-* values. BOTH
        // keys must be absent: Boot 4.2 still accepts the deprecated
        // server.forward-headers-strategy standalone (it only fails when both
        // are set), so a base/dev/test profile re-introducing the old key
        // would silently re-enable forwarded processing — the round-3 review
        // caught this guard checking the unified key only.
        for (String yml : new String[] { "application.yml", "application-dev.yml", "application-test.yml" }) {
            assertThat(property(yml, "server.request.header.forwarded.strategy"))
                    .as("%s must not enable forwarded-header processing", yml)
                    .isNull();
            assertThat(property(yml, "server.forward-headers-strategy"))
                    .as("%s must not enable forwarded-header processing through the deprecated key either", yml)
                    .isNull();
        }
    }

    @Test
    void prodProfileBindsIssuerWithoutDefaultToFailFast() throws Exception {
        // Phase A prod audit finding: issuer was the only base-profile default
        // still leaking into production (application.yml:
        // AUTH_SERVER_ISSUER:http://localhost:8080).
        assertThat(property("application-prod.yml", "spring.security.oauth2.authorizationserver.issuer"))
                .isEqualTo("${AUTH_SERVER_ISSUER}");
    }

    private String property(String yml, String key) throws java.io.IOException {
        List<PropertySource<?>> sources = loader.load(yml, new ClassPathResource(yml));
        assertThat(sources).as("%s must load", yml).isNotEmpty();
        for (PropertySource<?> source : sources) {
            Object value = source.getProperty(key);
            if (value != null) {
                return String.valueOf(value);
            }
        }
        return null;
    }
}
