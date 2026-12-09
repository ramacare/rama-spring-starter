package org.rama.demo.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.rama.entity.api.Api;
import org.rama.repository.api.ApiRepository;
import org.rama.service.GenericApiService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.core.ParameterizedTypeReference;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code rama.api.circuit-breaker.enabled=false} registers no registry and leaves every call
 * reaching the upstream, however many fail (starter#68).
 */
@Tag("integration")
@Tag("issue-68")
@SpringBootTest(properties = {
        "rama.api.response-timeout=300ms",
        "rama.api.circuit-breaker.enabled=false"
})
class GenericApiCircuitBreakerDisabledIT {

    private static final String API_ID = "generic-api-cb-disabled-it";
    private static final ParameterizedTypeReference<Map<String, Object>> MAP_TYPE =
            new ParameterizedTypeReference<>() {
            };

    @Autowired
    private ApplicationContext context;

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
    @Tag("TC-68-18")
    void disabled_registersNoRegistry_andCallsKeepReachingUpstream() {
        assertThat(context.containsBean("ramaApiCircuitBreakerRegistry")).isFalse();

        for (int i = 0; i < 12; i++) {
            genericApiService.callApi(API_ID, null, null, null, false, MAP_TYPE);
        }

        assertThat(upstream.hits()).isEqualTo(12);
    }
}
