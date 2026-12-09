package org.rama.autoconfigure;

import lombok.Data;
import lombok.Getter;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@Getter
@ConfigurationProperties(prefix = "rama")
public class RamaStarterProperties {
    private final Jpa jpa = new Jpa();
    private final StaticValues staticValues = new StaticValues();
    private final Revision revision = new Revision();
    private final Mongo mongo = new Mongo();
    private final Meilisearch meilisearch = new Meilisearch();
    private final Graphql graphql = new Graphql();
    private final Quartz quartz = new Quartz();
    private final Ftp ftp = new Ftp();
    private final ApiKey apiKey = new ApiKey();
    private final Api api = new Api();

    @Data
    public static class Jpa {
        private boolean enabled = true;
    }

    @Data
    public static class StaticValues {
        private boolean enabled = true;
        private String groupKey = "$StaticValue";
        private String currentUsernameFallbackKey;
        private Duration refreshTtl = Duration.ofMinutes(5);
    }

    @Data
    public static class Revision {
        private boolean enabled = true;
    }

    @Data
    public static class Mongo {
        private boolean enabled = true;
        private boolean deferredIndexesEnabled = true;
        /** Times a field-set must be queried -- cumulatively, not per window -- before its index is created. */
        private int deferredIndexThreshold = 100;
        /** How often accumulated usage is examined and qualifying indexes are created. */
        private Duration deferredIndexFlushInterval = Duration.ofMinutes(10);
    }

    @Data
    public static class Meilisearch {
        private boolean enabled = true;
        private boolean initializeIndexes = true;
    }

    @Data
    public static class Graphql {
        private boolean enabled = true;
    }

    @Data
    public static class Quartz {
        private List<String> allowedJobPackages = new ArrayList<>();
    }

    @Data
    public static class Ftp {
        private boolean enabled = false;
    }

    @Data
    public static class ApiKey {
        private boolean enabled = false;
    }

    /**
     * Outbound HTTP settings for {@link org.rama.service.GenericApiService}. These stop
     * {@code callApi} waiting on an unreachable or silent upstream, which during an incident
     * holds DB connections and contributes to Hikari pool exhaustion (see starter#66).
     *
     * <p>They are not a total deadline for the call: an upstream that keeps trickling data can
     * run past {@code responseTimeout}, and the wait for a pooled connection is limited
     * separately by Reactor Netty's pending-acquire timeout (45s by default).
     */
    @Data
    public static class Api {
        /** Maximum time to establish the TCP connection to an upstream API. */
        private Duration connectTimeout = Duration.ofSeconds(3);
        /** Maximum interval between network reads of the upstream response; not a limit on the whole call. */
        private Duration responseTimeout = Duration.ofSeconds(15);
        /** Per-api-id circuit breaker for {@code callApi} (starter#68). */
        private final ApiCircuitBreaker circuitBreaker = new ApiCircuitBreaker();
    }

    /**
     * {@code rama.api.circuit-breaker.*}: one breaker per api id. Only calls that get no answer
     * (connect failure, timeout, connection reset) or answer slowly count; an HTTP answer of any
     * status means the upstream is alive. Thresholds apply to every api id.
     */
    @Data
    public static class ApiCircuitBreaker {
        /** {@code false}: no breaker at all, even if a consumer declared {@code ramaApiCircuitBreakerRegistry}. */
        private boolean enabled = true;
        /** Open when this percentage of recorded calls in the window failed. */
        private float failureRateThreshold = 50;
        /**
         * A call slower than this counts as slow. Unset: follows {@code rama.api.response-timeout};
         * when that is {@code 0} (no timeout), no call counts as slow.
         */
        private @Nullable Duration slowCallDurationThreshold;
        /** Open when this percentage of calls in the window was slow. */
        private float slowCallRateThreshold = 50;
        /** Count-based window: the last N calls of one api id. */
        private int slidingWindowSize = 20;
        /** No decision before an api id has this many calls in the window. */
        private int minimumNumberOfCalls = 10;
        /** Cool-down before probe calls are let through. */
        private Duration waitDurationInOpenState = Duration.ofSeconds(30);
        /** Probe calls let through after the cool-down; the rest are still rejected meanwhile. */
        private int permittedNumberOfCallsInHalfOpenState = 3;
    }
}
