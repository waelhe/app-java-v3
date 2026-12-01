package com.marketplace.media;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * Registers {@link MediaProperties} and — only when every storage credential is
 * bound — the single {@link S3MediaStorage} bean. Spring owns the bean lifecycle:
 * the {@code destroyMethod} close hook shuts the presigner and client down with
 * the context.
 */
@Configuration
@EnableConfigurationProperties(MediaProperties.class)
class MediaConfig {

    /**
     * Round 11 (CodeRabbit 2026-12-01T15:30:50Z — the IikH finding): the
     * post-commit STAGING-KEY cleanup rides a BACKGROUND executor, never the
     * request thread. On a versioned AWS bucket one cleanup means the
     * versioning-status read + the per-key version enumeration + the batched
     * deletes (plus retries) — the confirmation's response used to WAIT for
     * all of it after the row was already UPLOADED. Virtual threads (the
     * house's {@code spring.threads.virtual.enabled=true}) make a
     * per-task-virtual-thread executor the documented JDK mechanism: no pool
     * sizing, no queue bound, each cleanup its own short-lived carrier-free
     * task. The staging lifecycle rule stays the authoritative backstop for
     * a lost/failed task; the cleanup never runs on rollback (the
     * synchronization is afterCommit-only, unchanged).
     *
     * <p><b>Round 12 (the Ly99 finding): {@code defaultCandidate = false}.</b>
     * Spring Boot's documented back-off rule replaces the auto-configured
     * {@code applicationTaskExecutor} the moment ANY Executor bean exists —
     * this dedicated bean would have silently become the app-wide executor
     * (the {@code @Async}/{@code @ApplicationModuleListener} legs ride it,
     * and {@code spring.task.execution.*} would stop applying to them). A
     * non-default candidate keeps the Boot executor in its place; the
     * {@code @Qualifier("mediaStorageCleanupExecutor")} injections resolve
     * this bean exactly as before.</p>
     */
    @Bean(name = "mediaStorageCleanupExecutor", defaultCandidate = false, destroyMethod = "close")
    Executor mediaStorageCleanupExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }

    @Bean(destroyMethod = "close")
    @Conditional(MediaStorageConfiguredCondition.class)
    S3MediaStorage s3MediaStorage(MediaProperties properties, Environment environment,
                                   CircuitBreakerRegistry circuitBreakerRegistry,
                                   ObjectPurgeLock objectPurgeLock) {
        // House fail-fast-in-prod pattern (JwkSourceProdHardening,
        // OAuth2ClientSecretInitializer — CodeRabbit #242 round 2): the
        // cleartext-endpoint escape hatch exists for local emulators only and
        // must fail startup if enabled under the prod profile, instead of
        // silently binding an http endpoint in production.
        if (properties.storage().allowInsecureEndpoint()
                && environment.acceptsProfiles(Profiles.of("prod"))) {
            throw new IllegalStateException(
                    "marketplace.media.storage.allow-insecure-endpoint must never be enabled in the"
                            + " prod profile — cleartext storage endpoints leak SigV4 credentials"
                            + " (CWE-319)");
        }
        // D.4 (compliance plan wave D — channel resilience): the storage's
        // isolation seam rides the auto-configured registry, so the
        // `mediaStorage` instance follows application.yml exactly like every
        // annotation-style instance (paymentProcessing et al.) — the programmatic
        // vs annotation difference is only WHERE the decorator is applied, not
        // how it is configured.
        CircuitBreaker mediaStorage = circuitBreakerRegistry.circuitBreaker("mediaStorage");
        return new S3MediaStorage(
                properties.storage(),
                properties.limits().presignTtl(),
                mediaStorage,
                objectPurgeLock
        );
    }
}
