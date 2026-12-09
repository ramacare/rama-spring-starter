package org.rama.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.rama.entity.api.Api;
import org.rama.repository.api.ApiHeaderSetRepository;
import org.rama.repository.api.ApiRepository;
import org.slf4j.LoggerFactory;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.codec.DecodingException;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.SlidingWindowType.COUNT_BASED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.lenient;

/**
 * Per-apiId circuit breaker in {@link GenericApiService#callApi} (starter#68). Only "no answer"
 * (connect failure, timeout, connection reset) and slow calls count against an endpoint; an HTTP
 * answer of any status means the upstream is alive.
 */
@Tag("unit")
@Tag("issue-68")
@ExtendWith(MockitoExtension.class)
class GenericApiServiceCircuitBreakerTest {

    private static final String API_ID = "cb-api";
    private static final ParameterizedTypeReference<Map<String, Object>> MAP_TYPE =
            new ParameterizedTypeReference<>() {
            };
    private static final Duration TIMEOUT_SHORT = Duration.ofMillis(150);
    private static final Duration TIMEOUT_LONG = Duration.ofSeconds(1);
    private static final String OK_BODY = "{\"ok\":true}";

    @Mock
    private ApiRepository apiRepository;

    @Mock
    private ApiHeaderSetRepository apiHeaderSetRepository;

    private HttpServer server;
    private ExecutorService upstreamExecutor;
    private int port;
    private final AtomicInteger hits = new AtomicInteger();
    private final AtomicReference<HttpHandler> upstream = new AtomicReference<>();

    private final Logger serviceLogger = (Logger) LoggerFactory.getLogger(GenericApiService.class);
    private final ListAppender<ILoggingEvent> serviceLogs = new ListAppender<>();
    private Level originalLogLevel;

    @BeforeEach
    void setUp() throws Exception {
        originalLogLevel = serviceLogger.getLevel();
        serviceLogger.setLevel(Level.INFO);
        serviceLogs.start();
        serviceLogger.addAppender(serviceLogs);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
        // Handlers run on their own threads so server.stop(0) does not wait out a stalled handler.
        upstreamExecutor = Executors.newCachedThreadPool();
        server.setExecutor(upstreamExecutor);
        server.createContext("/api", exchange -> {
            hits.incrementAndGet();
            upstream.get().handle(exchange);
        });
        server.createContext("/ok", exchange -> respond(exchange, 200, OK_BODY));
        server.start();
    }

    @AfterEach
    void tearDown() {
        serviceLogger.detachAppender(serviceLogs);
        serviceLogger.setLevel(originalLogLevel);
        if (server != null) {
            server.stop(0);
        }
        if (upstreamExecutor != null) {
            upstreamExecutor.shutdownNow();
        }
    }

    @Test
    @Tag("TC-68-01")
    void responseTimeouts_openBreaker_thenRejectWithoutCallingUpstream() {
        CircuitBreakerRegistry registry = testRegistry();
        stubApi(API_ID, apiUrl());
        GenericApiService service = service(TIMEOUT_SHORT, registry);
        trip(service, API_ID);
        int before = hits.get();
        // Same registry, but a timeout longer than the 2s stall: a call that reached the network
        // would take about 2s, so a bound well under that proves the rejection did no I/O without
        // racing a 150ms timeout on a busy CI runner.
        GenericApiService patient = service(Duration.ofSeconds(5), registry);

        long start = System.nanoTime();
        Optional<Map<String, Object>> result = patient.callApi(API_ID, null, null, null, false, MAP_TYPE);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

        assertThat(registry.circuitBreaker(API_ID).getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(result).isEmpty();
        assertThat(hits.get()).isEqualTo(before);
        assertThat(elapsedMs).as("a rejected call must not wait on the network").isLessThan(1_000L);
    }

    @Test
    @Tag("TC-68-02")
    void whenOpen_andThrowError_throwsIllegalStateCausedByCallNotPermitted() {
        CircuitBreakerRegistry registry = testRegistry();
        stubApi(API_ID, apiUrl());
        GenericApiService service = service(TIMEOUT_SHORT, registry);
        trip(service, API_ID);

        assertThatThrownBy(() -> service.callApi(API_ID, null, null, null, true, MAP_TYPE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Error calling API " + API_ID)
                .cause().isInstanceOf(CallNotPermittedException.class);
    }

    @Test
    @Tag("TC-68-03")
    void connectionRefused_opensBreaker() throws IOException {
        CircuitBreakerRegistry registry = testRegistry();
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        stubApi(API_ID, "http://127.0.0.1:" + closedPort + "/api");
        GenericApiService service = service(TIMEOUT_SHORT, registry);

        callTimes(service, API_ID, 4);

        assertThat(registry.circuitBreaker(API_ID).getState()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    @Test
    @Tag("TC-68-04")
    void midBodyResponseTimeout_countsAsNoAnswer() {
        CircuitBreakerRegistry registry = testRegistry();
        stubApi(API_ID, apiUrl());
        GenericApiService service = service(TIMEOUT_SHORT, registry);
        upstream.set(stallMidBody());

        callTimes(service, API_ID, 4);

        assertThat(registry.circuitBreaker(API_ID).getState()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    @Test
    @Tag("TC-68-05")
    void fastClientAndServerErrors_neverOpenBreaker() {
        CircuitBreakerRegistry registry = testRegistry();
        stubApi(API_ID, apiUrl());
        GenericApiService service = service(TIMEOUT_LONG, registry);
        HttpHandler[] answers = {
                status(400, "{}"),
                status(404, "{}"),
                status(502, "{\"Message\":\"[00404] HTTP 404 Not Found\"}"),
                status(503, "{}")
        };

        for (int i = 0; i < 8; i++) {
            upstream.set(answers[i % answers.length]);
            service.callApi(API_ID, null, null, null, false, MAP_TYPE);
        }

        assertThat(registry.circuitBreaker(API_ID).getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(hits.get()).isEqualTo(8);

        upstream.set(answers[2]);
        Throwable thrown = catchThrowable(() -> service.callApi(API_ID, null, null, null, true, MAP_TYPE));
        assertThat(thrown).isInstanceOf(IllegalStateException.class).cause()
                .isInstanceOfSatisfying(WebClientResponseException.class,
                        w -> assertThat(w.getStatusCode().value()).isEqualTo(502));
    }

    @Test
    @Tag("TC-68-06")
    void slowSuccessfulCalls_openBreaker() {
        CircuitBreakerRegistry registry = testRegistry(Duration.ofMillis(300));
        stubApi(API_ID, apiUrl());
        GenericApiService service = service(TIMEOUT_LONG, registry);
        upstream.set(delayed(200, 400));

        for (int i = 0; i < 4; i++) {
            assertThat(service.callApi(API_ID, null, null, null, false, MAP_TYPE)).isPresent();
        }

        assertThat(registry.circuitBreaker(API_ID).getState()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    @Test
    @Tag("TC-68-07")
    void slowServerErrors_countAsSlow() {
        CircuitBreakerRegistry registry = testRegistry(Duration.ofMillis(300));
        stubApi(API_ID, apiUrl());
        GenericApiService service = service(TIMEOUT_LONG, registry);
        upstream.set(delayed(502, 400));

        callTimes(service, API_ID, 4);

        CircuitBreaker breaker = registry.circuitBreaker(API_ID);
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(breaker.getMetrics().getSlowCallRate()).isEqualTo(100f);
    }

    @Test
    @Tag("TC-68-08")
    void breakersAreIsolatedPerApiId() {
        CircuitBreakerRegistry registry = testRegistry();
        stubApi("api-a", apiUrl());
        stubApi("api-b", "http://127.0.0.1:" + port + "/ok");
        GenericApiService service = service(TIMEOUT_SHORT, registry);

        trip(service, "api-a");

        assertThat(registry.circuitBreaker("api-a").getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(service.callApi("api-b", null, null, null, false, MAP_TYPE)).isPresent();
        assertThat(registry.circuitBreaker("api-b").getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    @Tag("TC-68-09")
    void halfOpen_successfulProbeCloses_failedProbeReopens() throws InterruptedException {
        CircuitBreakerRegistry registry = testRegistry();
        stubApi(API_ID, apiUrl());
        GenericApiService service = service(TIMEOUT_SHORT, registry);
        CircuitBreaker breaker = registry.circuitBreaker(API_ID);

        trip(service, API_ID);
        Thread.sleep(250);
        upstream.set(status(200, OK_BODY));
        assertThat(service.callApi(API_ID, null, null, null, false, MAP_TYPE)).isPresent();
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);

        trip(service, API_ID);
        Thread.sleep(250);
        upstream.set(stall());
        assertThat(service.callApi(API_ID, null, null, null, false, MAP_TYPE)).isEmpty();
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    @Test
    @Tag("TC-68-10")
    void failureBeforeHttpCall_doesNotTouchBreaker() {
        CircuitBreakerRegistry registry = testRegistry();
        // UriComponentsBuilder.build(true) rejects the unencoded space before any request is made.
        stubApi(API_ID, "http://127.0.0.1:" + port + "/has space");
        GenericApiService service = service(TIMEOUT_SHORT, registry);

        callTimes(service, API_ID, 8);

        assertThat(registry.find(API_ID)).isEmpty();
        assertThat(hits.get()).isZero();
    }

    @Test
    @Tag("TC-68-11")
    void withoutRegistry_neverRejects() {
        stubApi(API_ID, apiUrl());
        GenericApiService service = new GenericApiService(apiRepository, apiHeaderSetRepository, WebClient.builder(),
                JsonMapper.builder().build(), Duration.ofSeconds(1), TIMEOUT_SHORT);
        upstream.set(stall());

        callTimes(service, API_ID, 8);

        assertThat(hits.get()).isEqualTo(8);
    }

    @Test
    @Tag("TC-68-12")
    void undecodableBodyWhileHalfOpen_doesNotWedgeBreaker() throws InterruptedException {
        CircuitBreakerRegistry registry = testRegistry();
        stubApi(API_ID, apiUrl());
        GenericApiService service = service(TIMEOUT_SHORT, registry);
        trip(service, API_ID);
        Thread.sleep(250);
        int before = hits.get();

        upstream.set(status(200, "not json"));
        assertThat(service.callApi(API_ID, null, null, null, false, MAP_TYPE)).isEmpty();
        upstream.set(status(200, OK_BODY));
        assertThat(service.callApi(API_ID, null, null, null, false, MAP_TYPE)).isPresent();

        assertThat(hits.get()).as("the second probe must be let through").isEqualTo(before + 2);
        assertThat(registry.circuitBreaker(API_ID).getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    @Tag("TC-68-13")
    void unknownApiId_createsNoBreaker() {
        CircuitBreakerRegistry registry = testRegistry();
        GenericApiService service = service(TIMEOUT_SHORT, registry);

        service.callApi("missing", null, null, null, false, MAP_TYPE);

        assertThat(registry.getAllCircuitBreakers()).isEmpty();
    }

    @Test
    @Tag("TC-68-14")
    void rejectedCall_logsOutcomeRejected_andNoErrorLine() {
        CircuitBreakerRegistry registry = testRegistry();
        stubApi(API_ID, apiUrl());
        GenericApiService service = service(TIMEOUT_SHORT, registry);
        trip(service, API_ID);
        serviceLogs.list.clear();

        service.callApi(API_ID, null, null, null, false, MAP_TYPE);

        assertThat(serviceLogs.list).extracting(ILoggingEvent::getFormattedMessage)
                .anySatisfy(m -> assertThat(m).contains("apiId=" + API_ID, "status=null", "durationMs=0", "outcome=rejected"));
        assertThat(serviceLogs.list).noneMatch(e -> e.getLevel() == Level.ERROR);
    }

    @Test
    @Tag("TC-68-15")
    void opening_logsWarnTransitionNamingApiId() {
        CircuitBreakerRegistry registry = testRegistry();
        stubApi(API_ID, apiUrl());
        GenericApiService service = service(TIMEOUT_SHORT, registry);

        trip(service, API_ID);

        assertOpeningWasLoggedAsWarn();
    }

    @Test
    @Tag("TC-68-16")
    void breakerAlreadyInSuppliedRegistry_alsoLogsTransitions() {
        CircuitBreakerRegistry registry = testRegistry();
        registry.circuitBreaker(API_ID);
        stubApi(API_ID, apiUrl());
        GenericApiService service = service(TIMEOUT_SHORT, registry);

        trip(service, API_ID);

        assertOpeningWasLoggedAsWarn();
    }

    @Test
    @Tag("TC-68-23")
    void callerSideRequestError_doesNotCountAgainstApiId() {
        CircuitBreakerRegistry registry = testRegistry();
        stubApi(API_ID, apiUrl());
        GenericApiService service = service(TIMEOUT_SHORT, registry);
        upstream.set(status(200, OK_BODY));
        // Netty refuses a CR/LF header value while writing the request: the caller's input is bad,
        // the upstream was never asked.
        Map<String, String> badHeaders = Map.of("X-Bad", "a\r\nb");

        for (int i = 0; i < 8; i++) {
            service.callApi(API_ID, null, null, badHeaders, false, MAP_TYPE);
        }

        CircuitBreaker breaker = registry.circuitBreaker(API_ID);
        assertThat(hits.get()).isZero();
        assertThat(breaker.getMetrics().getNumberOfFailedCalls()).isZero();
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    @Tag("TC-68-24")
    void codecFailure_isNotNoAnswer_evenWithAnIoExceptionUnderneath() {
        // Jackson 2 codecs put JsonProcessingException (an IOException) under the DecodingException:
        // the upstream answered, with a body we could not read.
        assertThat(GenericApiService.isNoAnswer(new DecodingException("bad body", new IOException("parse error")))).isFalse();
        assertThat(GenericApiService.isNoAnswer(new IllegalStateException("wrapped", new ConnectException("refused")))).isTrue();
    }

    // --- helpers -------------------------------------------------------------------------------

    private void assertOpeningWasLoggedAsWarn() {
        assertThat(serviceLogs.list).anySatisfy(e -> {
            assertThat(e.getLevel()).isEqualTo(Level.WARN);
            assertThat(e.getFormattedMessage()).contains("[" + API_ID + "]", "CLOSED -> OPEN");
        });
    }

    /**
     * Slow threshold 2s: tests that are not about slowness must not have a probe re-open the
     * breaker because a CI runner paused for a few hundred milliseconds.
     */
    private static CircuitBreakerRegistry testRegistry() {
        return testRegistry(Duration.ofSeconds(2));
    }

    private static CircuitBreakerRegistry testRegistry(Duration slowCallDurationThreshold) {
        return CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                .slidingWindowType(COUNT_BASED)
                .slidingWindowSize(4)
                .minimumNumberOfCalls(4)
                .failureRateThreshold(50)
                .slowCallRateThreshold(50)
                .slowCallDurationThreshold(slowCallDurationThreshold)
                .waitDurationInOpenState(Duration.ofMillis(200))
                .permittedNumberOfCallsInHalfOpenState(1)
                .build());
    }

    private GenericApiService service(Duration responseTimeout, CircuitBreakerRegistry registry) {
        return new GenericApiService(apiRepository, apiHeaderSetRepository, WebClient.builder(),
                JsonMapper.builder().build(), Duration.ofSeconds(1), responseTimeout, registry);
    }

    private Api stubApi(String id, String url) {
        Api api = new Api();
        api.setId(id);
        api.setSourceApiMethod("GET");
        api.setSourceApiUrl(url);
        lenient().when(apiRepository.findById(id)).thenReturn(Optional.of(api));
        return api;
    }

    private String apiUrl() {
        return "http://127.0.0.1:" + port + "/api";
    }

    /** Leaves the breaker for {@code apiId} OPEN; {@code service} must use {@link #TIMEOUT_SHORT}. */
    private void trip(GenericApiService service, String apiId) {
        upstream.set(stall());
        callTimes(service, apiId, 4);
    }

    private void callTimes(GenericApiService service, String apiId, int times) {
        for (int i = 0; i < times; i++) {
            service.callApi(apiId, null, null, null, false, MAP_TYPE);
        }
    }

    private static HttpHandler stall() {
        return exchange -> {
            if (sleep(2_000)) {
                respond(exchange, 200, OK_BODY);
            }
        };
    }

    private static HttpHandler status(int code, String body) {
        return exchange -> respond(exchange, code, body);
    }

    private static HttpHandler delayed(int code, long delayMs) {
        return exchange -> {
            if (sleep(delayMs)) {
                respond(exchange, code, code < 400 ? OK_BODY : "{}");
            }
        };
    }

    /** Sends the 200 headers and part of the body, then goes silent. */
    private static HttpHandler stallMidBody() {
        return exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, 0);
            OutputStream os = exchange.getResponseBody();
            os.write("{\"ok\":".getBytes(StandardCharsets.UTF_8));
            os.flush();
            if (sleep(2_000)) {
                os.write("true}".getBytes(StandardCharsets.UTF_8));
                os.close();
            }
        };
    }

    private static void respond(HttpExchange exchange, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    /** @return false when interrupted (server shutting down), so the handler just gives up. */
    private static boolean sleep(long ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
