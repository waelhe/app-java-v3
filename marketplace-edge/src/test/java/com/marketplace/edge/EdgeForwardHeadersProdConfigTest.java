package com.marketplace.edge;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Edge twin of {@code ForwardHeadersProdConfigTest} (marketplace-app):
 * the round-7 full review on the 4.2.1 platform wave (2026-12-21) found
 * the app-module guard could not see this module&#39;s profile — the
 * deprecated {@code server.forward-headers-strategy} survived embedded in
 * the edge prod yml while the parent had already moved to Boot 4.2.1,
 * where the official release notes state "Setting both properties will
 * fail startup." This guard pins the migration for BOTH edge profiles:
 * prod carries the unified key (framework, the trusted-proxy boundary this
 * BFF requires) and never the deprecated one; the base profile leaves
 * forwarded processing unset (NONE) so local/dev boots do not honor
 * client-supplied forwarded headers.
 *
 * <p>Wire-level filter behavior is pinned by marketplace-app&#39;s
 * {@code ForwardedHeaderFilterBehaviorTest}; the live host-side check
 * (no external {@code SERVER_FORWARD_HEADERS_STRATEGY} may exist when the
 * 4.2.1 image deploys) is the operator&#39;s pre-deploy gate in the
 * hosting plan §8 item 16.</p>
 */
class EdgeForwardHeadersProdConfigTest {

    private final YamlPropertySourceLoader loader = new YamlPropertySourceLoader();

    @Test
    void prodProfileCarriesUnifiedKeyAndNotTheDeprecatedOne() throws Exception {
        // Boot 4.2 unified key — the deprecated server.forward-headers-strategy
        // migrated 2026-12-21 with the platform wave; setting both fails startup
        // per the 4.2 release notes, hence this also asserts the old key is GONE.
        assertThat(property("application-prod.yml", "server.request.header.forwarded.strategy"))
                .isEqualTo("framework");
        assertThat(property("application-prod.yml", "server.forward-headers-strategy"))
                .as("the deprecated key must be fully migrated away (setting both fails startup)")
                .isNull();
    }

    @Test
    void baseProfileLeavesForwardedProcessingUnset() throws Exception {
        // Trust boundary: only prod runs behind a trusted TLS-terminating proxy.
        // BOTH keys must be absent — Boot 4.2 still accepts the deprecated key
        // standalone (it only fails when both are set), so a base-profile
        // re-introduction of the old key would silently re-enable forwarded
        // processing.
        assertThat(property("application.yml", "server.request.header.forwarded.strategy"))
                .as("base profile must not enable forwarded-header processing")
                .isNull();
        assertThat(property("application.yml", "server.forward-headers-strategy"))
                .as("base profile must not enable it through the deprecated key either")
                .isNull();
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
