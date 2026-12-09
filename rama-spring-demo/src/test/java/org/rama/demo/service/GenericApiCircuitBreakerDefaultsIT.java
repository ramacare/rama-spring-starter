package org.rama.demo.service;

import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The starter's registry defaults, the slow-call threshold following {@code rama.api.response-timeout}
 * when unset, and coexistence with a consumer's own, unrelated {@link CircuitBreakerRegistry}
 * (starter#68).
 */
@Tag("integration")
@Tag("issue-68")
@SpringBootTest(properties = "rama.api.response-timeout=40s")
@Import(GenericApiCircuitBreakerDefaultsIT.UnrelatedRegistry.class)
class GenericApiCircuitBreakerDefaultsIT {

    @TestConfiguration(proxyBeanMethods = false)
    static class UnrelatedRegistry {
        @Bean
        CircuitBreakerRegistry otherRegistry() {
            return CircuitBreakerRegistry.ofDefaults();
        }
    }

    @Autowired
    @Qualifier("ramaApiCircuitBreakerRegistry")
    private CircuitBreakerRegistry starterRegistry;

    @Autowired
    private CircuitBreakerRegistry byType;

    @Autowired
    private ApplicationContext context;

    @Test
    @Tag("TC-68-21")
    void slowThresholdUnset_followsResponseTimeout_andDefaultsApply() {
        CircuitBreakerConfig config = starterRegistry.getDefaultConfig();

        assertThat(config.getSlowCallDurationThreshold()).isEqualTo(Duration.ofSeconds(40));
        assertThat(config.getSlidingWindowSize()).isEqualTo(20);
        assertThat(config.getMinimumNumberOfCalls()).isEqualTo(10);
        assertThat(config.getFailureRateThreshold()).isEqualTo(50f);
        assertThat(config.getSlowCallRateThreshold()).isEqualTo(50f);
        assertThat(config.getWaitIntervalFunctionInOpenState().apply(1)).isEqualTo(30_000L);
        assertThat(config.getPermittedNumberOfCallsInHalfOpenState()).isEqualTo(3);
        assertThat(config.isAutomaticTransitionFromOpenToHalfOpenEnabled()).isFalse();
    }

    @Test
    @Tag("TC-68-22")
    void unrelatedConsumerRegistry_coexists_andByTypeInjectionStaysUnambiguous() {
        assertThat(byType).isSameAs(context.getBean("otherRegistry"));
        assertThat(starterRegistry).isNotSameAs(byType);
    }
}
