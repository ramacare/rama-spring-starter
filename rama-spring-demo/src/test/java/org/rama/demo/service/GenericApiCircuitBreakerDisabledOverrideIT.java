package org.rama.demo.service;

import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.rama.entity.api.Api;
import org.rama.repository.api.ApiRepository;
import org.rama.service.GenericApiService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.ParameterizedTypeReference;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code rama.api.circuit-breaker.enabled=false} wins even over a consumer bean declared under the
 * starter's registry name: the service gets no breaker (starter#68).
 */
@Tag("integration")
@Tag("issue-68")
@SpringBootTest(properties = {
        "rama.api.response-timeout=300ms",
        "rama.api.circuit-breaker.enabled=false"
})
@Import(GenericApiCircuitBreakerDisabledOverrideIT.ConsumerRegistry.class)
class GenericApiCircuitBreakerDisabledOverrideIT {

    private static final String API_ID = "generic-api-cb-disabled-override-it";
    private static final ParameterizedTypeReference<Map<String, Object>> MAP_TYPE =
            new ParameterizedTypeReference<>() {
            };

    @TestConfiguration(proxyBeanMethods = false)
    static class ConsumerRegistry {
        @Bean
        CircuitBreakerRegistry ramaApiCircuitBreakerRegistry() {
            return CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                    .slidingWindowSize(2)
                    .minimumNumberOfCalls(2)
                    .build());
        }
    }

    @Autowired
    @Qualifier("ramaApiCircuitBreakerRegistry")
    private CircuitBreakerRegistry consumerRegistry;

    @Autowired
    private GenericApiService genericApiService;

    @Autowired
    private ApiRepository apiRepository;

    private SlowUpstream upstream;

    @BeforeEach
    void setUp() throws Exception {
        upstream = new SlowUpstream();
        Api api = new Api();
        api.setId(API_ID);
        api.setSourceApiMethod("GET");
        api.setSourceApiUrl(upstream.url());
        apiRepository.save(api);
    }

    @AfterEach
    void tearDown() {
        apiRepository.deleteById(API_ID);
        upstream.close();
    }

    @Test
    @Tag("TC-68-19")
    void disabled_winsOverConsumerRegistryBean() {
        for (int i = 0; i < 6; i++) {
            genericApiService.callApi(API_ID, null, null, null, false, MAP_TYPE);
        }

        assertThat(upstream.hits()).isEqualTo(6);
        assertThat(consumerRegistry.find(API_ID)).isEmpty();
    }
}
