package org.rama.autoconfigure;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code ramaApiCircuitBreakerRegistry} built straight from {@link RamaStarterProperties}, without a
 * Spring context (starter#68).
 */
@Tag("unit")
@Tag("issue-68")
class RamaApiCircuitBreakerRegistryTest {

    /**
     * {@code rama.api.response-timeout=0} means "no timeout" to Reactor Netty. With the slow
     * threshold unset, following it must not hand Resilience4j a zero threshold (which it rejects,
     * failing startup over a property the consumer never set): no timeout means nothing is slow.
     */
    @Test
    @Tag("TC-68-25")
    void responseTimeoutZero_withSlowThresholdUnset_buildsAndNeverCountsCallsSlow() {
        RamaStarterProperties properties = new RamaStarterProperties();
        properties.getApi().setResponseTimeout(Duration.ZERO);

        CircuitBreakerRegistry registry = new RamaStarterAutoConfiguration().ramaApiCircuitBreakerRegistry(properties);

        assertThat(registry.getDefaultConfig().getSlowCallDurationThreshold()).isGreaterThan(Duration.ofDays(365));
    }
}
