package org.rama.service;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.netty.channel.ChannelOption;
import tools.jackson.databind.json.JsonMapper;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.rama.entity.api.Api;
import org.rama.entity.api.ApiHeaderSet;
import org.rama.repository.api.ApiHeaderSetRepository;
import org.rama.repository.api.ApiRepository;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.core.codec.CodecException;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.netty.http.client.HttpClient;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
public class GenericApiService {
    private final ApiRepository apiRepository;
    private final ApiHeaderSetRepository apiHeaderSetRepository;
    private final WebClient webClient;
    private final JsonMapper objectMapper;
    private final @Nullable CircuitBreakerRegistry circuitBreakerRegistry;

    /**
     * Creates the service without a circuit breaker: every call reaches the upstream, as before
     * starter#68.
     */
    public GenericApiService(ApiRepository apiRepository, ApiHeaderSetRepository apiHeaderSetRepository, WebClient.Builder webClientBuilder, JsonMapper objectMapper, Duration connectTimeout, Duration responseTimeout) {
        this(apiRepository, apiHeaderSetRepository, webClientBuilder, objectMapper, connectTimeout, responseTimeout, null);
    }

    /**
     * @param circuitBreakerRegistry source of one circuit breaker per api id (the breaker's name is
     *                               the api id); {@code null} disables the breaker. Only calls that
     *                               get no answer (connect failure, timeout, connection reset) or
     *                               answer slowly count against an api id — an HTTP answer of any
     *                               status means the upstream is alive. See starter#68.
     */
    public GenericApiService(ApiRepository apiRepository, ApiHeaderSetRepository apiHeaderSetRepository, WebClient.Builder webClientBuilder, JsonMapper objectMapper, Duration connectTimeout, Duration responseTimeout, @Nullable CircuitBreakerRegistry circuitBreakerRegistry) {
        this.apiRepository = apiRepository;
        this.apiHeaderSetRepository = apiHeaderSetRepository;
        this.objectMapper = objectMapper;
        this.circuitBreakerRegistry = circuitBreakerRegistry;
        if (circuitBreakerRegistry != null) {
            // Also the breakers a consumer-supplied registry already holds, not only future ones.
            circuitBreakerRegistry.getAllCircuitBreakers().forEach(GenericApiService::logStateTransitions);
            circuitBreakerRegistry.getEventPublisher().onEntryAdded(event -> logStateTransitions(event.getAddedEntry()));
        }

        // Clone the (shared, singleton) builder before attaching the connector so the timeout
        // stays scoped to this service and never leaks into the WebClient.Builder other beans
        // (e.g. PdfService) build from.
        this.webClient = webClientBuilder.clone()
                .clientConnector(new ReactorClientHttpConnector(createHttpClient(connectTimeout, responseTimeout)))
                .build();
    }

    static HttpClient createHttpClient(Duration connectTimeout, Duration responseTimeout) {
        // compress(true) is explicit because only the no-arg ReactorClientHttpConnector applies
        // it by default; the constructor taking an HttpClient uses the client exactly as given.
        return HttpClient.create()
                .compress(true)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, Math.toIntExact(connectTimeout.toMillis()))
                .responseTimeout(responseTimeout);
    }

    public <T, U> Optional<T> callApi(String apiId, U requestBody, Map<String, String> queryParams, Map<String, String> headers, boolean throwError, ParameterizedTypeReference<T> returnType) {
        Optional<Api> apiOpt = apiRepository.findById(apiId);
        if (apiOpt.isEmpty()) {
            if (throwError) {
                throw new NoSuchElementException("API not found by id: " + apiId);
            }
            return Optional.empty();
        }

        Api api = apiOpt.get();
        HttpMethod method = null;
        String host = null;
        long startNanos = System.nanoTime();
        // Set only once a permission is held; every held permission ends in exactly one of
        // onSuccess / onError / releasePermission, or a half-open breaker would wedge.
        CircuitBreaker breaker = null;
        boolean outcomeReported = false;
        try {
            String uri = resolveUri(api.getSourceApiUrl(), queryParams);
            URI targetUri = UriComponentsBuilder.fromUriString(uri).build(true).toUri();
            host = targetUri.getHost();
            Map<String, String> finalHeaders = buildFinalHeaders(api, headers);
            String contentTypeValue = finalHeaders.getOrDefault("Content-Type", MediaType.APPLICATION_JSON_VALUE);
            MediaType contentType = MediaType.parseMediaType(contentTypeValue);
            method = HttpMethod.valueOf(api.getSourceApiMethod());

            // Acquired only now: a failure while preparing the request is a configuration or data
            // problem, not an upstream one, and must not count against the api id.
            if (circuitBreakerRegistry != null) {
                CircuitBreaker candidate = circuitBreakerRegistry.circuitBreaker(apiId);
                if (!candidate.tryAcquirePermission()) {
                    throw CallNotPermittedException.createCallNotPermittedException(candidate);
                }
                breaker = candidate;
            }

            // Restarted here because buildFinalHeaders can wait on a DB connection, and that wait
            // must not be reported as latency of the upstream host.
            startNanos = System.nanoTime();
            ResponseEntity<T> response = webClient
                    .method(method)
                    .uri(targetUri)
                    .contentType(contentType)
                    .accept(MediaType.APPLICATION_JSON)
                    .headers(httpHeaders -> {
                        if (!finalHeaders.isEmpty()) {
                            finalHeaders.forEach((key, value) -> {
                                if (!key.equalsIgnoreCase("Content-Type")) {
                                    httpHeaders.add(key, value);
                                }
                            });
                        }
                    })
                    .body((method == HttpMethod.GET || method == HttpMethod.DELETE || requestBody == null)
                            ? BodyInserters.empty()
                            : MediaType.APPLICATION_FORM_URLENCODED.includes(contentType)
                                    ? BodyInserters.fromValue(toFormString(requestBody))
                                    : BodyInserters.fromValue(requestBody))
                    .retrieve()
                    .toEntity(returnType)
                    .block();
            if (breaker != null) {
                breaker.onSuccess(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
                outcomeReported = true;
            }

            Integer status = response != null ? response.getStatusCode().value() : null;
            logApiCall(apiId, method, host, status, elapsedMillis(startNanos), "success");

            if (response != null && response.hasBody()) {
                return Optional.ofNullable(response.getBody());
            }
            return Optional.empty();
        } catch (CallNotPermittedException rejected) {
            // Thrown only by the permission check above: the upstream was never called. No ERROR
            // line — during an outage it would be one per call.
            logApiCall(apiId, method, host, null, 0L, "rejected");
            if (throwError) {
                throw new IllegalStateException("Error calling API " + apiId, rejected);
            }
            return Optional.empty();
        } catch (Exception ex) {
            if (breaker != null && !outcomeReported) {
                recordOutcome(breaker, ex, System.nanoTime() - startNanos);
                outcomeReported = true;
            }
            Integer status = ex instanceof WebClientResponseException wcre ? wcre.getStatusCode().value() : null;
            logApiCall(apiId, method, host, status, elapsedMillis(startNanos), "failure");
            log.error("API [{}] failed. host={}, exceptionType={}, message={}",
                    apiId, host, ex.getClass().getName(), ex.getMessage());
            if (!throwError && ex instanceof WebClientResponseException responseException) {
                try {
                    T entity = responseException.getResponseBodyAs(returnType);
                    return Optional.ofNullable(entity);
                } catch (Exception ignored) {
                }
            }
            if (throwError) {
                throw new IllegalStateException("Error calling API " + apiId, ex);
            }
            return Optional.empty();
        } finally {
            if (breaker != null && !outcomeReported) {
                breaker.releasePermission();
            }
        }
    }

    /** WARN when a breaker starts rejecting calls for its api id, INFO for every other state change. */
    private static void logStateTransitions(CircuitBreaker breaker) {
        breaker.getEventPublisher().onStateTransition(event -> {
            CircuitBreaker.StateTransition transition = event.getStateTransition();
            CircuitBreaker.State to = transition.getToState();
            CircuitBreaker.Metrics metrics = breaker.getMetrics();
            String format = "Circuit breaker for API [{}] {} -> {} (failureRate={}%, slowCallRate={}%)";
            Object[] args = {breaker.getName(), transition.getFromState(), to, metrics.getFailureRate(), metrics.getSlowCallRate()};
            if (to == CircuitBreaker.State.OPEN || to == CircuitBreaker.State.FORCED_OPEN) {
                log.warn(format, args);
            } else {
                log.info(format, args);
            }
        });
    }

    /**
     * Reports a failed call to its breaker. Only "no answer" counts as an error. An HTTP error
     * status means the upstream answered — some upstreams return business results as 5xx — so it
     * is recorded as a success (its duration still feeds the slow-call rule). Anything else, such
     * as a 2xx body that cannot be decoded, is neither.
     */
    private static void recordOutcome(CircuitBreaker breaker, Exception ex, long durationNanos) {
        if (isNoAnswer(ex)) {
            breaker.onError(durationNanos, TimeUnit.NANOSECONDS, ex);
        } else if (ex instanceof WebClientResponseException response && response.getStatusCode().value() >= 400) {
            breaker.onSuccess(durationNanos, TimeUnit.NANOSECONDS);
        } else {
            breaker.releasePermission();
        }
    }

    /**
     * Whether {@code ex} means the upstream gave no answer: it could not be reached, the connection
     * dropped, or it went silent past the response timeout. Decided by the cause chain, because a
     * timeout that fires after the headers arrived surfaces wrapped in a response exception that
     * carries the 2xx status.
     *
     * <p>{@link WebClientRequestException} alone is not enough: WebClient wraps caller-side errors
     * in it too (a CR/LF header value, no encoder for the body), and one caller's bad input must not
     * cut the api id off for everyone. A {@link CodecException} anywhere in the chain means the
     * upstream answered with a body we could not read — Jackson 2 codecs put an {@code IOException}
     * under it — so it never counts.
     */
    static boolean isNoAnswer(Throwable ex) {
        boolean transportFailure = false;
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable current = ex; current != null && seen.add(current); current = current.getCause()) {
            if (current instanceof CodecException) {
                return false;
            }
            if (current instanceof IOException
                    || current instanceof java.util.concurrent.TimeoutException
                    || current instanceof io.netty.handler.timeout.TimeoutException) {
                transportFailure = true;
            }
        }
        return transportFailure;
    }

    private static long elapsedMillis(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    /**
     * Structured, per-call latency line so an incident can pin the slow backend directly:
     * api id, HTTP method, target host, response status (when known), duration and outcome.
     */
    private void logApiCall(String apiId, HttpMethod method, String host, Integer status, long durationMs, String outcome) {
        log.info("API call apiId={} method={} host={} status={} durationMs={} outcome={}",
                apiId, method, host, status, durationMs, outcome);
    }

    public <T, U> Optional<T> callApi(String apiId, U requestBody, Map<String, String> queryParams) {
        return callApi(apiId, requestBody, queryParams, null, false, determineReturnType(apiId));
    }

    public <T, U> Optional<T> callApi(String apiId, U requestBody) {
        return callApi(apiId, requestBody, null, null, false, determineReturnType(apiId));
    }

    public <T, U> Optional<T> callApi(String apiId, U requestBody, Map<String, String> queryParams, boolean throwError) {
        return callApi(apiId, requestBody, queryParams, null, throwError, determineReturnType(apiId));
    }

    public <T, U> Optional<T> callApi(String apiId, U requestBody, Map<String, String> queryParams, Map<String, String> headers, boolean throwError) {
        return callApi(apiId, requestBody, queryParams, headers, throwError, determineReturnType(apiId));
    }

    private <T> ParameterizedTypeReference<T> determineReturnType(String apiId) {
        try {
            StackTraceElement caller = Thread.currentThread().getStackTrace()[3];
            Class<?> callingClass = Class.forName(caller.getClassName());
            Method callingMethod = Arrays.stream(callingClass.getDeclaredMethods())
                    .filter(method -> method.getName().equals(caller.getMethodName()))
                    .findFirst()
                    .orElseThrow();

            org.rama.annotation.ApiReturnType annotation = Arrays.stream(callingMethod.getAnnotationsByType(org.rama.annotation.ApiReturnType.class))
                    .filter(apiReturnType -> apiReturnType.apiId().isEmpty() || apiReturnType.apiId().equals(apiId))
                    .findFirst()
                    .orElse(null);

            if (annotation == null) {
                return new ParameterizedTypeReference<>() {
                };
            }

            return new ParameterizedTypeReference<>() {
                @Override
                public @NonNull Type getType() {
                    return new ParameterizedType() {
                        @Override
                        public Type @NonNull [] getActualTypeArguments() {
                            return annotation.actualTypeArguments();
                        }

                        @Override
                        public @NonNull Type getRawType() {
                            return annotation.rawType();
                        }

                        @Override
                        public Type getOwnerType() {
                            return null;
                        }
                    };
                }
            };
        } catch (Exception ex) {
            return new ParameterizedTypeReference<>() {
            };
        }
    }

    private String resolveUri(String uri, Map<String, String> queryParams) {
        if (queryParams == null || queryParams.isEmpty()) {
            return uri;
        }
        Map<String, String> queryMap = new HashMap<>(queryParams);
        Pattern pattern = Pattern.compile("\\{(.*?)}");
        Matcher matcher = pattern.matcher(uri);
        while (matcher.find()) {
            String key = matcher.group(1);
            if (queryMap.containsKey(key)) {
                uri = uri.replace("{" + key + "}", queryMap.get(key));
                queryMap.remove(key);
            }
        }
        String resolvedUri = uri;
        UriComponentsBuilder builder = UriComponentsBuilder.fromUriString(resolvedUri);
        queryMap.forEach((key, value) -> {
            if (!resolvedUri.contains("{" + key + "}")) {
                builder.queryParam(key, value);
            }
        });
        return builder.build(true).toUriString();
    }

    public Map<String, String> buildFinalHeaders(Api api, Map<String, String> customHeaders) {
        Map<String, String> merged = new LinkedHashMap<>();
        try {
            String headerSetId = api.getApiHeaderSetId();
            if (headerSetId != null && !headerSetId.isBlank()) {
                apiHeaderSetRepository.findById(headerSetId).ifPresent(headerSet -> merged.putAll(flattenHeaderSet(headerSet)));
            }
        } catch (Exception ignored) {
        }
        if (customHeaders != null && !customHeaders.isEmpty()) {
            merged.putAll(customHeaders);
        }
        return merged;
    }

    public Map<String, String> flattenHeaderSet(ApiHeaderSet headerSet) {
        Map<String, String> result = new LinkedHashMap<>();
        if (headerSet.getHeaders() == null) {
            return result;
        }
        for (Map<String, String> header : headerSet.getHeaders()) {
            if (header == null) {
                continue;
            }
            String key = header.get("key");
            if (key == null || key.isBlank() || !header.containsKey("value")) {
                continue;
            }
            result.put(key, header.get("value"));
        }
        return result;
    }

    private String toFormString(Object body) {
        Map<?, ?> form = body instanceof Map<?, ?> map ? map : objectMapper.convertValue(body, Map.class);
        return form.entrySet().stream()
                .map(entry -> encode(String.valueOf(entry.getKey())) + "=" + encode(String.valueOf(entry.getValue())))
                .reduce((left, right) -> left + "&" + right)
                .orElse("");
    }

    private String encode(String input) {
        return URLEncoder.encode(input, StandardCharsets.UTF_8);
    }

}
