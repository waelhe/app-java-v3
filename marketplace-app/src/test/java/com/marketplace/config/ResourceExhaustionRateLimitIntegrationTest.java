package com.marketplace.config;

import test.config.IntegrationContainers;

import com.marketplace.identity.User;
import com.marketplace.identity.UserRepository;
import com.marketplace.identity.UserRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * F-002/F-005/F-006 (the CodeRabbit review's per-key isolation Majors): the
 * three resource-exhaustion surfaces' per-CALLER tier — the isolation fact
 * itself. The per-caller tier's budget is one caller's ALONE: exhausting one
 * caller's budget must never consume ANOTHER caller's permissions (the
 * shared-budget starvation the review flagged), and the rejection must
 * carry the documented RL-001 problem contract.
 *
 * <p>Each surface's per-caller config is shrunk to
 * {@code limit-for-period=1} with {@code timeout-duration=0} via test
 * properties — the same official Resilience4j Spring Boot binding channel
 * production uses (relaxed binding from yml/env); the GLOBAL aggregate
 * tier (100/min per instance, or 60/min for ad clicks) stays untouched,
 * so the second caller's passing call proves the PER-KEY isolation, not a
 * global window refill.
 *
 * <p>The three isolation keys mirror the production annotations: the
 * placement tier keys on the authenticated principal (a JWT subject —
 * {@code jwt()} post-processors place the real resource-server token
 * type), the password-reset tier on the source address
 * ({@code HttpServletRequest.getRemoteAddr()} — the ad-click counter's own
 * established source identity), and the ad-click tier on the
 * (source, listing) pair.
 *
 * <p><b>Flyway is enabled explicitly (the house pattern —
 * EventPublicationActuatorSmoke's own pair):</b> the {@code test} profile
 * disables Flyway and lets Hibernate {@code ddl-auto: create-drop} build
 * the schema from the JPA entities alone — but the password-reset surface
 * reads the LOGIN STORE ({@code auth_users}, V13 — Spring Security's
 * {@code JdbcUserDetailsManager.userExists}, never a JPA entity), so
 * without the real migrations the store's relation does not exist and the
 * endpoint answers 500 instead of the enumeration-safe 202.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=none",
        "resilience4j.ratelimiter.configs.orderplaceperbuyer.limit-for-period=1",
        "resilience4j.ratelimiter.configs.orderplaceperbuyer.limit-refresh-period=60s",
        "resilience4j.ratelimiter.configs.orderplaceperbuyer.timeout-duration=0",
        "resilience4j.ratelimiter.configs.passwordresetrequestpersource.limit-for-period=1",
        "resilience4j.ratelimiter.configs.passwordresetrequestpersource.limit-refresh-period=60s",
        "resilience4j.ratelimiter.configs.passwordresetrequestpersource.timeout-duration=0",
        "resilience4j.ratelimiter.configs.adclickpersource.limit-for-period=1",
        "resilience4j.ratelimiter.configs.adclickpersource.limit-refresh-period=60s",
        "resilience4j.ratelimiter.configs.adclickpersource.timeout-duration=0"
})
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
class ResourceExhaustionRateLimitIntegrationTest {

    @Container
    @ServiceConnection
    @SuppressWarnings({"resource", "rawtypes"}) // Lifecycle managed by @Testcontainers; raw type matches the established container pattern.
    static PostgreSQLContainer postgres = IntegrationContainers.postgres();

    @Container
    @ServiceConnection
    @SuppressWarnings("resource") // Lifecycle managed by @Testcontainers; connection details via RedisContainerConnectionDetailsFactory.
    static GenericContainer<?> redis = IntegrationContainers.redis();

    /** The JWT subject buyer A authenticates as (user row below). */
    private static final String BUYER_A = "exhaustion-isolation-buyer-a";

    /** The JWT subject buyer B authenticates as — the isolation witness. */
    private static final String BUYER_B = "exhaustion-isolation-buyer-b";

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private UserRepository userRepository;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders
                .webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
        // The identity provider resolves the user id by JWT subject — both
        // buyers' rows must exist so the first call's business logic reaches
        // its own domain answer (the empty-cart 409) instead of the user
        // lookup's failure.
        userRepository.findBySubject(BUYER_A)
                .orElseGet(() -> userRepository.save(User.create(
                        BUYER_A, "buyer-a@rate-limit.test", "Buyer A", UserRole.CONSUMER)));
        userRepository.findBySubject(BUYER_B)
                .orElseGet(() -> userRepository.save(User.create(
                        BUYER_B, "buyer-b@rate-limit.test", "Buyer B", UserRole.CONSUMER)));
    }

    @Test
    @DisplayName("orderplaceperbuyer: buyer A's exhausted budget never starves buyer B")
    void orderPlacementIsBoundedPerBuyerNotAcrossBuyers() throws Exception {
        // (1) Buyer A's first call runs the business logic — the empty-cart
        // 409 is the domain's own answer, never a limiter artifact.
        mockMvc.perform(post("/api/v1/orders")
                        .with(SecurityMockMvcRequestPostProcessors.jwt()
                                .jwt(j -> j.subject(BUYER_A))
                                .authorities(new SimpleGrantedAuthority("ROLE_CONSUMER")))
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isConflict());

        // (2) Buyer A's second call inside the window: the per-buyer
        // rejection BEFORE any business code, with the RL-001 contract.
        mockMvc.perform(post("/api/v1/orders")
                        .with(SecurityMockMvcRequestPostProcessors.jwt()
                                .jwt(j -> j.subject(BUYER_A))
                                .authorities(new SimpleGrantedAuthority("ROLE_CONSUMER")))
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.errorCode").value("RL-001"))
                .andExpect(jsonPath("$.category").value("rate-limit"));

        // (3) THE ISOLATION: buyer B's first call runs the business logic —
        // buyer A's exhausted budget is buyer A's alone.
        mockMvc.perform(post("/api/v1/orders")
                        .with(SecurityMockMvcRequestPostProcessors.jwt()
                                .jwt(j -> j.subject(BUYER_B))
                                .authorities(new SimpleGrantedAuthority("ROLE_CONSUMER")))
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isConflict());
    }

    @Test
    @DisplayName("passwordresetrequestpersource: one source's exhausted budget never starves another")
    void passwordResetRequestsAreBoundedPerSourceNotAcrossSources() throws Exception {
        // The enumeration-safe body works both calls: an unknown address's
        // 202 is the contract's own shape (a silent no-op beneath).
        String body = "{\"email\":\"rate-limit-isolation@test.local\"}";

        // (1) Source A's first call: the 202 acceptance.
        mockMvc.perform(post("/api/v1/auth/password-reset/request")
                        .with(remoteAddr("203.0.113.10"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isAccepted());

        // (2) Source A's second call inside the window: the per-source 429.
        mockMvc.perform(post("/api/v1/auth/password-reset/request")
                        .with(remoteAddr("203.0.113.10"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.errorCode").value("RL-001"))
                .andExpect(jsonPath("$.category").value("rate-limit"));

        // (3) THE ISOLATION: source B's first call still runs the mail
        // surface's contract — source A's exhausted budget is A's alone.
        mockMvc.perform(post("/api/v1/auth/password-reset/request")
                        .with(remoteAddr("203.0.113.11"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isAccepted());
    }

    @Test
    @DisplayName("adclickpersource: one source's exhausted budget spans all listings, not other sources")
    void adClicksAreBoundedPerSourceAcrossListings() throws Exception {
        // Unknown listings answer the counter's honest 404 no-op; that
        // business result is visible beneath the source limiter.
        UUID firstListing = UUID.randomUUID();
        UUID secondListing = UUID.randomUUID();

        // (1) Source A's first click on listing A reaches the domain and returns 404.
        mockMvc.perform(post("/api/v1/ads/listings/" + firstListing + "/clicks")
                        .with(remoteAddr("198.51.100.20")))
                .andExpect(status().isNotFound());

        // (2) Source A rotates to a DIFFERENT listing. The same source-wide
        // budget is exhausted before another campaign lookup can run.
        mockMvc.perform(post("/api/v1/ads/listings/" + secondListing + "/clicks")
                        .with(remoteAddr("198.51.100.20")))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.errorCode").value("RL-001"))
                .andExpect(jsonPath("$.category").value("rate-limit"));

        // (3) Source B still reaches the domain on listing A. Source A's
        // campaign-less traffic cannot spend Source B's permits or the
        // instance-wide aggregate backstop.
        mockMvc.perform(post("/api/v1/ads/listings/" + firstListing + "/clicks")
                        .with(remoteAddr("198.51.100.21")))
                .andExpect(status().isNotFound());
    }

    /**
     * The source-address setter for the public surfaces' per-source keys —
     * {@code HttpServletRequest.getRemoteAddr()}, the ad-click counter's own
     * established source identity (the production annotation's SpEL key).
     */
    private static org.springframework.test.web.servlet.request.RequestPostProcessor remoteAddr(String address) {
        return request -> {
            request.setRemoteAddr(address);
            return request;
        };
    }
}
