package com.marketplace.config;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Round 10 (CodeRabbit 2026-12-01T13:03:40Z on 5c1f37f48): the
 * {@code mediaStorage} circuit-breaker instance's documented
 * {@code ignore-exceptions} list — the {@code PaymentProcessingResilienceFilesTest}
 * pin for the media twin.
 *
 * <p>Nothing at runtime rejects an instance that silently loses its
 * {@code ignore-exceptions} list — the breaker just starts counting
 * {@code S3CapabilityException} (the 401/403 capability-permission
 * reclassification {@code S3MediaStorage} performs inside the decorated
 * supplier) as channel outages: repeated static capability
 * misconfigurations would open the SHARED breaker the upload-confirmation
 * legs ({@code copyVerifiedObject}) ride, failing NEW confirmations
 * before the copy. The pinned list keeps the
 * {@code paymentProcessing}/{@code aiChat} posture honest for the media
 * channel: an ignored exception "is ignored and neither counts as failure
 * nor success" (Resilience4j's documented instance setting).</p>
 */
class MediaStorageResilienceFilesTest {

    /** The exception family the mediaStorage breaker must ignore. */
    private static final List<String> EXPECTED_NON_CHANNEL_FAILURES =
            List.of("com.marketplace.media.S3CapabilityException",
                    "com.marketplace.media.S3SourcePreconditionException");

    @SuppressWarnings("unchecked")
    private static List<String> mediaStorageIgnoreList() throws IOException {
        Path yml = Paths.get("src/main/resources/application.yml");
        try (var in = Files.newInputStream(yml)) {
            Map<String, Object> root = new Yaml().load(in);
            Map<String, Object> resilience = (Map<String, Object>) root.get("resilience4j");
            Map<String, Object> circuitBreaker = (Map<String, Object>) resilience.get("circuitbreaker");
            Map<String, Object> instances = (Map<String, Object>) circuitBreaker.get("instances");
            Map<String, Object> mediaStorage = (Map<String, Object>) instances.get("mediaStorage");
            return (List<String>) mediaStorage.get("ignore-exceptions");
        }
    }

    @Test
    void theMediaStorageCircuitIgnoresTheCapabilityPermissionDebtFamily() throws IOException {
        List<String> ignored = mediaStorageIgnoreList();
        assertThat(ignored)
                .as("the mediaStorage instance carries its documented ignore-exceptions list — "
                        + "losing it silently would count capability-permission denials as "
                        + "channel outages and open the breaker upload confirmations ride")
                .isNotNull();
        assertThat(ignored).containsExactlyElementsOf(EXPECTED_NON_CHANNEL_FAILURES);
    }
}
