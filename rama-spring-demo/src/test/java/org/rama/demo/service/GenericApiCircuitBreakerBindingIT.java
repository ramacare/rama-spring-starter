package org.rama.demo.service;

import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.SlidingWindowType;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves each {@code rama.api.circuit-breaker.*} property reaches its own setting of the starter's
 * registry (starter#68). Every value is distinct, so two properties swapped into each other's
 * place would fail.
 */
@Tag("integration")
@Tag("issue-68")
@SpringBootTest(properties = {
        "rama.api.response-timeout=300ms",
        "rama.api.circuit-breaker.failure-rate-threshold=41",
        "rama.api.circuit-breaker.slow-call-duration-threshold=7s",
        "rama.api.circuit-breaker.slow-call-rate-threshold=43",
        "rama.api.circuit-breaker.sliding-window-size=17",
        "rama.api.circuit-breaker.minimum-number-of-calls=13",
        "rama.api.circuit-breaker.wait-duration-in-open-state=19s",
        "rama.api.circuit-breaker.permitted-number-of-calls-in-half-open-state=5"
})
class GenericApiCircuitBreakerBindingIT {

    @Autowired
    @Qualifier("ramaApiCircuitBreakerRegistry")
    private CircuitBreakerRegistry registry;

    @Test
    @Tag("TC-68-17")
    void circuitBreakerProperties_eachLandOnTheirOwnSetting() {
        CircuitBreakerConfig config = registry.getDefaultConfig();

        assertThat(config.getFailureRateThreshold()).isEqualTo(41f);
        assertThat(config.getSlowCallDurationThreshold()).isEqualTo(Duration.ofSeconds(7));
        assertThat(config.getSlowCallRateThreshold()).isEqualTo(43f);
        assertThat(config.getSlidingWindowSize()).isEqualTo(17);
        assertThat(config.getMinimumNumberOfCalls()).isEqualTo(13);
        assertThat(config.getWaitIntervalFunctionInOpenState().apply(1)).isEqualTo(19_000L);
        assertThat(config.getPermittedNumberOfCallsInHalfOpenState()).isEqualTo(5);
        assertThat(config.getSlidingWindowType()).isEqualTo(SlidingWindowType.COUNT_BASED);
    }
}
