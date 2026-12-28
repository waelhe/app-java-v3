package com.marketplace.config;

import io.github.resilience4j.spring6.ratelimiter.configure.RateLimiterConfigurationProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class RateLimiterEnvironmentBindingTest {

    @Test
    void canonicalEnvironmentVariableNamesBindActualResilience4jRateLimiterMaps() {
        MockEnvironment environment = new MockEnvironment();
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                Map.of(
                        "RESILIENCE4J_RATELIMITER_INSTANCES_ORDERPLACE_LIMITFORPERIOD", "37",
                        "RESILIENCE4J_RATELIMITER_CONFIGS_ADCLICKPERSOURCE_LIMITFORPERIOD", "23"
                )));
        ConfigurationPropertySources.attach(environment);

        RateLimiterConfigurationProperties properties = Binder.get(environment)
                .bind("resilience4j.ratelimiter", RateLimiterConfigurationProperties.class)
                .orElseThrow(() -> new IllegalStateException("RateLimiter configuration did not bind"));

        assertNotNull(properties.getInstances().get("orderplace"));
        assertEquals(37, properties.getInstances().get("orderplace").getLimitForPeriod());
        assertNotNull(properties.getConfigs().get("adclickpersource"));
        assertEquals(23, properties.getConfigs().get("adclickpersource").getLimitForPeriod());
    }
}
