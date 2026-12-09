# GenericApiService Circuit Breaker Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Give `GenericApiService.callApi` a per-apiId circuit breaker that, after enough no-answer or slow calls, rejects calls to that apiId immediately for a cool-down instead of letting each one wait the 15s response timeout.

**Architecture:** Resilience4j `CircuitBreaker` used directly inside `GenericApiService` (no Spring Cloud abstraction). The service acquires permission right before the HTTP exchange and reports exactly one outcome per permission; it alone decides what counts as a failure ("no answer" only — HTTP status never counts). The registry is built by the top-level `RamaStarterAutoConfiguration` from `rama.api.circuit-breaker.*` and passed into a new 7-arg constructor.

**Tech Stack:** Java 17, Spring Boot 4.0.3, WebClient + Reactor Netty, Resilience4j 2.3.0 (`resilience4j-circuitbreaker`), JUnit 5, Mockito, AssertJ, `com.sun.net.httpserver.HttpServer` as the fake upstream.

**Spec:** `docs/superpowers/specs/2026-12-09-generic-api-circuit-breaker-design.md` — read it before starting; this plan argues from it.

## Global Constraints

- **`68`** in this plan is the starter GitLab issue number for this work (`ramacare/backend/rama-spring-starter`). Replace it everywhere before writing code. If no issue number has been given, stop and ask.
- Work on branch `68-generic-api-circuit-breaker` cut from `main` (Tasks 1–3), then backport to `release/4.4.x` — the line production `ramaservice` runs — on `fix/68-generic-api-circuit-breaker-4.4.x` (Task 4). Never push or open merge requests without the user's go-ahead.
- `io.github.resilience4j:resilience4j-circuitbreaker` in `rama-spring-core/pom.xml`, **no `<version>`** (Spring Cloud BOM `2025.1.1` → `spring-cloud-circuitbreaker-dependencies` 5.0.1 → `resilience4j-bom` 2.3.0), **not `<optional>`**.
- One breaker per apiId; the breaker's name is the apiId.
- **No answer** = the cause chain contains `WebClientRequestException`, `java.io.IOException`, `java.util.concurrent.TimeoutException`, or `io.netty.handler.timeout.TimeoutException`. HTTP status codes never count as failures.
- A rejected call: `throwError=false` → `Optional.empty()`; `throwError=true` → `new IllegalStateException("Error calling API " + apiId, CallNotPermittedException.createCallNotPermittedException(breaker))`. It never reaches upstream and never goes through the existing `catch` block.
- The existing public 6-arg constructor keeps its signature and today's behaviour (no breaker).
- Properties under `rama.api.circuit-breaker.`: `enabled=true`, `failure-rate-threshold=50`, `slow-call-duration-threshold` unset → `rama.api.response-timeout`, `slow-call-rate-threshold=50`, `sliding-window-size=20` (count-based), `minimum-number-of-calls=10`, `wait-duration-in-open-state=30s`, `permitted-number-of-calls-in-half-open-state=3`. Automatic open→half-open transition stays off.
- Registry bean: name `ramaApiCircuitBreakerRegistry`, `@Bean(defaultCandidate = false)`, `@ConditionalOnMissingBean(name = "ramaApiCircuitBreakerRegistry")`, `@ConditionalOnProperty(prefix = "rama.api.circuit-breaker", name = "enabled", havingValue = "true", matchIfMissing = true)`, declared on top-level `RamaStarterAutoConfiguration` only (CLAUDE.md: never a bean-inspecting condition on a nested `@Configuration`).
- Tests (CLAUDE.md): unit = `@Tag("unit")`, `*Test.java`, `rama-spring-core`; integration = `@Tag("integration")`, `*IT.java`, `rama-spring-demo`. Every new test method carries `@Tag("TC-68-nn")` on the method, numbered **TC-68-01 … TC-68-22 exactly as assigned below**; `@Tag("issue-68")` on each new class. Existing tests are not retagged.
- Commit messages end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

## Review Focus

1. A half-open probe that ends in neither success nor no-answer (2xx with an undecodable body) must free its permission — the breaker must not wedge rejecting everything. → Task 1, TC-68-12.
2. An unknown apiId must not create a breaker — the registry stays bounded by the rows of `api`. → Task 1, TC-68-13.
3. A rejected call must come back without any network wait (well under the response timeout). → Task 1, TC-68-01 elapsed assertion.
4. `rama.api.circuit-breaker.enabled=false` must win even when a consumer declared a bean named `ramaApiCircuitBreakerRegistry`. → Task 3, TC-68-19.
5. A consumer that raises `rama.api.response-timeout` without setting the slow threshold must have the slow threshold move with it. → Task 3, TC-68-21.

---

### Task 1: Circuit breaker inside `GenericApiService`

**Files:**
- Modify: `rama-spring-core/pom.xml` (add dependency next to the other runtime deps)
- Modify: `rama-spring-core/src/main/java/org/rama/service/GenericApiService.java` (constructor at :40, `callApi` at :62-134)
- Create: `rama-spring-core/src/test/java/org/rama/service/GenericApiServiceCircuitBreakerTest.java`
- Also: commit the spec and this plan on the new branch (Step 0)

**Interfaces:**
- Consumes: nothing from other tasks.
- Produces:
  - `public GenericApiService(ApiRepository apiRepository, ApiHeaderSetRepository apiHeaderSetRepository, WebClient.Builder webClientBuilder, JsonMapper objectMapper, Duration connectTimeout, Duration responseTimeout, @Nullable CircuitBreakerRegistry circuitBreakerRegistry)` (`org.jspecify.annotations.Nullable`). `null` = no breaker.
  - The 6-arg constructor delegates to it with `null`.
  - `static boolean isNoAnswer(Throwable ex)` (package-private) — the classification in Global Constraints, walking `getCause()` with a guard against cycles.

- [ ] **Step 0: Branch and commit the design docs**

```bash
git switch -c 68-generic-api-circuit-breaker
git add docs/superpowers/specs/2026-12-09-generic-api-circuit-breaker-design.md docs/superpowers/plans/2026-12-09-generic-api-circuit-breaker.md
git commit -m "docs(api): design and plan for GenericApiService circuit breaker (#68)"
```

- [ ] **Step 1: Write the test class scaffolding**

`GenericApiServiceCircuitBreakerTest`, `@Tag("unit") @Tag("issue-68") @ExtendWith(MockitoExtension.class)`, same `HttpServer` + cached-thread-pool setup/teardown as `GenericApiServiceTest`. Context `/api` counts hits in an `AtomicInteger hits` and delegates to a swappable `AtomicReference<HttpHandler> upstream`, so a test can change upstream behaviour mid-test; context `/ok` always answers `200 {"ok":true}` immediately and is not counted. Helpers:
- `CircuitBreakerRegistry testRegistry()` → `CircuitBreakerRegistry.of(CircuitBreakerConfig.custom().slidingWindowType(COUNT_BASED).slidingWindowSize(4).minimumNumberOfCalls(4).failureRateThreshold(50).slowCallRateThreshold(50).slowCallDurationThreshold(Duration.ofMillis(300)).waitDurationInOpenState(Duration.ofMillis(200)).permittedNumberOfCallsInHalfOpenState(1).build())`
- `GenericApiService service(Duration responseTimeout, CircuitBreakerRegistry registry)` → 7-arg constructor, connect timeout 1s.
- `Api stubApi(String id, String url)` → lenient `apiRepository.findById(id)` stub, method `GET`.
- Upstream handlers: `stall()` (sleep 2s then 200), `status(int code, String body)` (immediate), `delayed(int code, long ms)`, `stallMidBody()` (`sendResponseHeaders(200, 0)`, write `{"ok":`, flush, sleep 2s).
- `void trip(GenericApiService s, String apiId)` → sets `upstream` to `stall()` and makes 4 calls with `s` (which the test built with response timeout 150ms), leaving the breaker `OPEN`.

- [ ] **Step 2: Write the failing tests**

Timeout-driven tests build the service with `responseTimeout = 150ms`; slow-call tests with `1s`.

```java
@Test @Tag("TC-68-01")
void responseTimeouts_openBreaker_thenRejectWithoutCallingUpstream() {
    // trip(service, API_ID); int before = hits.get();
    // long start = nanoTime(); Optional<?> r = service.callApi(API_ID, null, null, null, false, MAP_TYPE);
    assertThat(registry.circuitBreaker(API_ID).getState()).isEqualTo(CircuitBreaker.State.OPEN);
    assertThat(r).isEmpty();
    assertThat(hits.get()).isEqualTo(before);
    assertThat(elapsedMs).isLessThan(150L);   // Review Focus 3: no network wait
}

@Test @Tag("TC-68-02")
void whenOpen_andThrowError_throwsIllegalStateCausedByCallNotPermitted() {
    // trip, then:
    assertThatThrownBy(() -> service.callApi(API_ID, null, null, null, true, MAP_TYPE))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Error calling API " + API_ID)
        .cause().isInstanceOf(CallNotPermittedException.class);
}

@Test @Tag("TC-68-03")
void connectionRefused_opensBreaker()            // url on a port from a closed ServerSocket; 4 calls → OPEN

@Test @Tag("TC-68-04")
void midBodyResponseTimeout_countsAsNoAnswer()   // stallMidBody(); 4 calls → OPEN

@Test @Tag("TC-68-05")
void fastClientAndServerErrors_neverOpenBreaker() {
    // 8 calls cycling status(400), status(404), status(502, "{\"Message\":\"[00404] HTTP 404 Not Found\"}"), status(503, "{}")
    assertThat(registry.circuitBreaker(API_ID).getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    assertThat(hits.get()).isEqualTo(8);
    // one more call against status(502, ...) with throwError=true — the response exception is still there
    Throwable thrown = catchThrowable(() -> service.callApi(API_ID, null, null, null, true, MAP_TYPE));
    assertThat(thrown).isInstanceOf(IllegalStateException.class).cause()
        .isInstanceOfSatisfying(WebClientResponseException.class, w -> assertThat(w.getStatusCode().value()).isEqualTo(502));
}

@Test @Tag("TC-68-06")
void slowSuccessfulCalls_openBreaker()           // delayed(200, 400); responseTimeout 1s; 4 calls → OPEN; all 4 returned a body

@Test @Tag("TC-68-07")
void slowServerErrors_countAsSlow()              // delayed(502, 400); responseTimeout 1s; 4 calls → OPEN, getMetrics().getSlowCallRate() == 100f

@Test @Tag("TC-68-08")
void breakersAreIsolatedPerApiId() {
    // stubApi("api-a", ".../api") and stubApi("api-b", ".../ok")
    // trip(service, "api-a");
    assertThat(registry.circuitBreaker("api-a").getState()).isEqualTo(OPEN);
    assertThat(service.callApi("api-b", null, null, null, false, MAP_TYPE)).isPresent();
    assertThat(registry.circuitBreaker("api-b").getState()).isEqualTo(CLOSED);
}

@Test @Tag("TC-68-09")
void halfOpen_successfulProbeCloses_failedProbeReopens() {
    // trip; sleep 250ms; upstream = status(200, "{\"ok\":true}"); call → present, state CLOSED
    // trip again; sleep 250ms; upstream = stall(); call → empty, state OPEN
}

@Test @Tag("TC-68-10")
void failureBeforeHttpCall_doesNotTouchBreaker() {
    // stubApi(API_ID, "http://127.0.0.1:" + port + "/has space")  — build(true) rejects the space
    // 8 calls, throwError=false
    assertThat(registry.find(API_ID)).isEmpty();
    assertThat(hits.get()).isZero();
}

@Test @Tag("TC-68-11")
void withoutRegistry_neverRejects()              // 6-arg constructor, stall(), 8 calls → hits == 8

@Test @Tag("TC-68-12")
void undecodableBodyWhileHalfOpen_doesNotWedgeBreaker() {
    // trip; sleep 250ms
    // upstream = status(200, "not json") with Content-Type application/json → call returns empty
    // upstream = status(200, "{\"ok\":true}") → call returns body
    assertThat(hits.get()).isEqualTo(before + 2);   // the second probe was let through
    assertThat(registry.circuitBreaker(API_ID).getState()).isEqualTo(CLOSED);
}

@Test @Tag("TC-68-13")
void unknownApiId_createsNoBreaker() {
    // apiRepository.findById("missing") → Optional.empty() (Mockito default)
    service.callApi("missing", null, null, null, false, MAP_TYPE);
    assertThat(registry.getAllCircuitBreakers()).isEmpty();
}
```

- [ ] **Step 3: Run to verify they fail**

Run: `mvn -pl rama-spring-core test -Dtest=GenericApiServiceCircuitBreakerTest`
Expected: compilation failure — `io.github.resilience4j` does not exist / no 7-arg `GenericApiService` constructor.

- [ ] **Step 4: Add the dependency to `rama-spring-core/pom.xml`** (Global Constraints: no version, not optional).

- [ ] **Step 5: Implement the constructor, `isNoAnswer`, and the breaker gate in `callApi`**

Keep everything up to and including `HttpMethod.valueOf` outside the breaker. Get the breaker (`registry.circuitBreaker(apiId)`) only at the HTTP stage, so TC-10/TC-13 see no entry. The rejection path returns/throws before the existing `try`/`catch` can see it, and logs nothing yet (Task 2 adds its log line). Outcome reporting must end every acquired permission in exactly one of `onSuccess` / `onError` / `releasePermission`, using `durationNanos = System.nanoTime() - startNanos`:

```java
// sketch of the decision, not the full method
if (breaker != null && !breaker.tryAcquirePermission()) { /* reject per Global Constraints */ }
boolean reported = false;
try {
    response = webClient...block();
    if (breaker != null) { breaker.onSuccess(durationNanos, NANOSECONDS); reported = true; }
    ...existing success handling...
} catch (Exception ex) {
    if (breaker != null && !reported) {
        if (isNoAnswer(ex))                                   breaker.onError(durationNanos, NANOSECONDS, ex);
        else if (ex instanceof WebClientResponseException w
                 && w.getStatusCode().value() >= 400)         breaker.onSuccess(durationNanos, NANOSECONDS);
        else                                                  breaker.releasePermission();
        reported = true;
    }
    ...existing failure handling, unchanged...
} finally {
    if (breaker != null && !reported) breaker.releasePermission();
}
```

Exceptions thrown during request preparation happen before permission is acquired and must not touch the breaker (restructure the existing single `try` so preparation failures keep today's handling but skip the breaker).

- [ ] **Step 6: Run to verify they pass**

Run: `mvn -pl rama-spring-core test -Dtest=GenericApiServiceCircuitBreakerTest`
Expected: 13 tests, 0 failures.

- [ ] **Step 7: Run the whole core suite**

Run: `mvn -pl rama-spring-core test`
Expected: BUILD SUCCESS; `GenericApiServiceTest` unchanged and green.

- [ ] **Step 8: Commit**

```bash
git add rama-spring-core/pom.xml rama-spring-core/src/main/java/org/rama/service/GenericApiService.java rama-spring-core/src/test/java/org/rama/service/GenericApiServiceCircuitBreakerTest.java
git commit -m "feat(api): per-apiId circuit breaker in GenericApiService.callApi (#68)"
```

---

### Task 2: Log rejected calls and breaker state changes

**Files:**
- Modify: `rama-spring-core/src/main/java/org/rama/service/GenericApiService.java`
- Modify: `rama-spring-core/src/test/java/org/rama/service/GenericApiServiceCircuitBreakerTest.java`

**Interfaces:**
- Consumes: Task 1's 7-arg constructor, `testRegistry()`, `trip(...)`.
- Produces: no new API. Log lines, all through `GenericApiService`'s own `log`:
  - rejected: existing `logApiCall(apiId, method, host, null, 0L, "rejected")` → `API call apiId=… method=… host=… status=null durationMs=0 outcome=rejected` at INFO, and **no** ERROR line;
  - transition: `Circuit breaker for API [{apiId}] {from} -> {to} (failureRate={}%, slowCallRate={}%)` — WARN when `to` is `OPEN` or `FORCED_OPEN`, INFO otherwise.

- [ ] **Step 1: Write the failing tests** (capture with a logback `ListAppender` on `GenericApiService`, as `GenericApiServiceTest` does)

```java
@Test @Tag("TC-68-14")
void rejectedCall_logsOutcomeRejected_andNoErrorLine() {
    // trip; serviceLogs.list.clear(); one more call
    assertThat(messages()).anySatisfy(m -> assertThat(m).contains("apiId=" + API_ID, "durationMs=0", "outcome=rejected"));
    assertThat(serviceLogs.list).noneMatch(e -> e.getLevel() == Level.ERROR);
}

@Test @Tag("TC-68-15")
void opening_logsWarnTransitionNamingApiId() {
    // trip
    assertThat(serviceLogs.list).anySatisfy(e -> {
        assertThat(e.getLevel()).isEqualTo(Level.WARN);
        assertThat(e.getFormattedMessage()).contains("[" + API_ID + "]", "CLOSED -> OPEN");
    });
}

@Test @Tag("TC-68-16")
void breakerAlreadyInSuppliedRegistry_alsoLogsTransitions() {
    // CircuitBreakerRegistry registry = testRegistry(); registry.circuitBreaker(API_ID);  — before constructing the service
    // construct service with that registry; trip
    // same WARN assertion as TC-15
}
```

- [ ] **Step 2: Run to verify they fail**

Run: `mvn -pl rama-spring-core test -Dtest=GenericApiServiceCircuitBreakerTest`
Expected: TC-14/15/16 fail (no `outcome=rejected` line, no WARN transition); TC-01…13 pass.

- [ ] **Step 3: Implement**

Rejection path calls `logApiCall(..., null, 0L, "rejected")`. In the 7-arg constructor, when the registry is non-null, attach the transition logger to `registry.getAllCircuitBreakers()` and to every future entry via `registry.getEventPublisher().onEntryAdded(...)`, using `getEventPublisher().onStateTransition(...)` and `getMetrics().getFailureRate()` / `getSlowCallRate()`.

- [ ] **Step 4: Run to verify they pass**

Run: `mvn -pl rama-spring-core test`
Expected: BUILD SUCCESS, 16 circuit breaker tests green.

- [ ] **Step 5: Commit**

```bash
git add rama-spring-core/src/main/java/org/rama/service/GenericApiService.java rama-spring-core/src/test/java/org/rama/service/GenericApiServiceCircuitBreakerTest.java
git commit -m "feat(api): log rejected calls and circuit breaker state changes (#68)"
```

---

### Task 3: `rama.api.circuit-breaker.*` wiring, integration tests, docs

**Files:**
- Modify: `rama-spring-autoconfigure/src/main/java/org/rama/autoconfigure/RamaStarterProperties.java:88-94` (class `Api`)
- Modify: `rama-spring-autoconfigure/src/main/java/org/rama/autoconfigure/RamaStarterAutoConfiguration.java:327-333` (`genericApiService`) + new registry bean beside it
- Create in `rama-spring-demo/src/test/java/org/rama/demo/service/`:
  `GenericApiCircuitBreakerBindingIT.java`, `GenericApiCircuitBreakerDisabledIT.java`, `GenericApiCircuitBreakerDisabledOverrideIT.java`, `GenericApiCircuitBreakerConsumerOverrideIT.java`, `GenericApiCircuitBreakerDefaultsIT.java`
- Modify: `CLAUDE.md` ("Outbound API client" block, ~line 153), `docs/consumer-manual.md`, `docs/extension-points.md`

**Interfaces:**
- Consumes: Task 1's 7-arg constructor.
- Produces:
  - `RamaStarterProperties.Api.getCircuitBreaker()` → `RamaStarterProperties.ApiCircuitBreaker` (`@Data`, field `private final ApiCircuitBreaker circuitBreaker = new ApiCircuitBreaker();` in `Api`) with `boolean enabled`, `float failureRateThreshold`, `@Nullable Duration slowCallDurationThreshold`, `float slowCallRateThreshold`, `int slidingWindowSize`, `int minimumNumberOfCalls`, `Duration waitDurationInOpenState`, `int permittedNumberOfCallsInHalfOpenState` — defaults from Global Constraints.
  - `CircuitBreakerRegistry ramaApiCircuitBreakerRegistry(RamaStarterProperties properties)` with the annotations in Global Constraints; slow threshold = `slowCallDurationThreshold != null ? it : api.getResponseTimeout()`.
  - `genericApiService(..., RamaStarterProperties properties, @Qualifier("ramaApiCircuitBreakerRegistry") ObjectProvider<CircuitBreakerRegistry> circuitBreakerRegistry)` passes `enabled ? circuitBreakerRegistry.getIfAvailable() : null`.

Every IT class carries `@Tag("integration") @Tag("issue-68")`. The three that call the service (`Disabled`, `DisabledOverride`, `ConsumerOverride`) follow `GenericApiTimeoutBindingIT`: a real `HttpServer` upstream with a hit counter, an `Api` row saved in `@BeforeEach` and deleted in `@AfterEach`. `Binding` and `Defaults` only inspect beans and need no upstream. Tests that need the breaker to trip set `rama.api.response-timeout=300ms` and point at a handler that sleeps 5s. Consumer beans come from a static nested `@TestConfiguration` imported with `@Import`.

- [ ] **Step 1: Write the failing integration tests**

```java
// GenericApiCircuitBreakerBindingIT — properties: response-timeout=300ms, failure-rate-threshold=41,
// slow-call-duration-threshold=7s, slow-call-rate-threshold=43, sliding-window-size=17,
// minimum-number-of-calls=13, wait-duration-in-open-state=19s, permitted-number-of-calls-in-half-open-state=5
@Test @Tag("TC-68-17")
void circuitBreakerProperties_eachLandOnTheirOwnSetting() {
    CircuitBreakerConfig c = registry.getDefaultConfig();   // @Autowired @Qualifier("ramaApiCircuitBreakerRegistry")
    assertThat(c.getFailureRateThreshold()).isEqualTo(41f);
    assertThat(c.getSlowCallDurationThreshold()).isEqualTo(Duration.ofSeconds(7));
    assertThat(c.getSlowCallRateThreshold()).isEqualTo(43f);
    assertThat(c.getSlidingWindowSize()).isEqualTo(17);
    assertThat(c.getMinimumNumberOfCalls()).isEqualTo(13);
    assertThat(c.getWaitIntervalFunctionInOpenState().apply(1)).isEqualTo(19_000L);
    assertThat(c.getPermittedNumberOfCallsInHalfOpenState()).isEqualTo(5);
    assertThat(c.getSlidingWindowType()).isEqualTo(SlidingWindowType.COUNT_BASED);
}

// GenericApiCircuitBreakerDisabledIT — enabled=false, response-timeout=300ms
@Test @Tag("TC-68-18")
void disabled_registersNoRegistry_andCallsKeepReachingUpstream() {
    assertThat(context.containsBean("ramaApiCircuitBreakerRegistry")).isFalse();
    // 12 calls → hits == 12
}

// GenericApiCircuitBreakerDisabledOverrideIT — enabled=false, response-timeout=300ms,
// consumer @Bean CircuitBreakerRegistry ramaApiCircuitBreakerRegistry() with window 2 / minimum 2
@Test @Tag("TC-68-19")
void disabled_winsOverConsumerRegistryBean() {
    // 6 calls → hits == 6
    assertThat(consumerRegistry.find(API_ID)).isEmpty();
}

// GenericApiCircuitBreakerConsumerOverrideIT — response-timeout=300ms,
// consumer @Bean CircuitBreakerRegistry ramaApiCircuitBreakerRegistry() with window 2 / minimum 2
@Test @Tag("TC-68-20")
void consumerRegistryUnderStarterName_replacesStarters_andIsUsed() {
    assertThat(registry.getDefaultConfig().getSlidingWindowSize()).isEqualTo(2);
    // 2 calls, then a 3rd
    assertThat(registry.circuitBreaker(API_ID).getState()).isEqualTo(CircuitBreaker.State.OPEN);
    assertThat(hits.get()).isEqualTo(2);
}

// GenericApiCircuitBreakerDefaultsIT — only rama.api.response-timeout=40s,
// consumer @Bean CircuitBreakerRegistry otherRegistry() (unrelated name)
@Test @Tag("TC-68-21")
void slowThresholdUnset_followsResponseTimeout_andDefaultsApply() {
    CircuitBreakerConfig c = starterRegistry.getDefaultConfig();   // @Qualifier("ramaApiCircuitBreakerRegistry")
    assertThat(c.getSlowCallDurationThreshold()).isEqualTo(Duration.ofSeconds(40));
    assertThat(c.getSlidingWindowSize()).isEqualTo(20);
    assertThat(c.getMinimumNumberOfCalls()).isEqualTo(10);
    assertThat(c.getFailureRateThreshold()).isEqualTo(50f);
    assertThat(c.getSlowCallRateThreshold()).isEqualTo(50f);
    assertThat(c.getWaitIntervalFunctionInOpenState().apply(1)).isEqualTo(30_000L);
    assertThat(c.getPermittedNumberOfCallsInHalfOpenState()).isEqualTo(3);
    assertThat(c.isAutomaticTransitionFromOpenToHalfOpenEnabled()).isFalse();
}

@Test @Tag("TC-68-22")
void unrelatedConsumerRegistry_coexists_andByTypeInjectionStaysUnambiguous() {
    // @Autowired CircuitBreakerRegistry byType;  (no qualifier)
    assertThat(byType).isSameAs(context.getBean("otherRegistry"));
    assertThat(starterRegistry).isNotSameAs(byType);
}
```

- [ ] **Step 2: Run to verify they fail**

Run: `mvn -pl rama-spring-demo -am verify -Dgroups=issue-68`
Expected: the unit tests from Tasks 1–2 pass; the ITs fail (no `ramaApiCircuitBreakerRegistry` bean / `rama.api.circuit-breaker.*` unbound).

- [ ] **Step 3: Implement the properties class, the registry bean and the `genericApiService` wiring** per this task's Interfaces block.

- [ ] **Step 4: Run to verify they pass**

Run: `mvn -pl rama-spring-demo -am verify -Dgroups=issue-68`
Expected: BUILD SUCCESS, 22 tests (TC-68-01 … 22).

- [ ] **Step 5: Update the docs**

- `CLAUDE.md`, "Outbound API client" block: one bullet per `rama.api.circuit-breaker.*` property with its default; per-apiId scope; what counts (no answer / slow only, HTTP status never); what a rejected call returns; `outcome=rejected` and the WARN transition line; override by declaring `ramaApiCircuitBreakerRegistry`; `enabled=false` wins over that override. End with `See starter#68`.
- `docs/consumer-manual.md`: an `### Upgrading past <first version containing this> — GenericApiService has a circuit breaker` entry in "Upgrading" (on by default; what callers see; how to disable); the properties in "### Full Reference"; a `### Outbound API circuit breaker` subsection under "## 6. Optional Features" with tuning guidance and the log lines to grep during an incident.
- `docs/extension-points.md`: under the existing `WebClient.Builder and GenericApiService` paragraph, how to replace `ramaApiCircuitBreakerRegistry` and that an unrelated `CircuitBreakerRegistry` of the consumer's is left alone.

- [ ] **Step 6: Full build**

Run: `mvn clean install`
Expected: BUILD SUCCESS (all modules, unit + integration).

- [ ] **Step 7: Commit**

```bash
git add rama-spring-autoconfigure/src/main/java/org/rama/autoconfigure/RamaStarterProperties.java rama-spring-autoconfigure/src/main/java/org/rama/autoconfigure/RamaStarterAutoConfiguration.java rama-spring-demo/src/test/java/org/rama/demo/service/GenericApiCircuitBreaker*IT.java CLAUDE.md docs/consumer-manual.md docs/extension-points.md
git commit -m "feat(api): wire rama.api.circuit-breaker.* and document the breaker (#68)"
```

---

### Task 4: Backport to `release/4.4.x`

Same flow as `fix/66-generic-api-timeouts-and-metrics-4.4.x`: cherry-pick with `-x`, tags unchanged.

**Files:** the same files as Tasks 1–3 (not the spec/plan docs — that commit stays on `main`).

**Interfaces:**
- Consumes: the three `feat(api)` commits from Tasks 1–3, in order.
- Produces: branch `fix/68-generic-api-circuit-breaker-4.4.x` ready for a merge request into `release/4.4.x`.

- [ ] **Step 1: Cut the backport branch**

```bash
git fetch origin
git switch -c fix/68-generic-api-circuit-breaker-4.4.x origin/release/4.4.x
```

- [ ] **Step 2: Cherry-pick the three feature commits in order**

Run: `git cherry-pick -x <task-1-sha> <task-2-sha> <task-3-sha>`
Expected: Tasks 1–2 apply cleanly (`GenericApiService.java`, `rama-spring-core/pom.xml` and the core tests are identical on both lines). Task 3 may conflict only in `RamaStarterAutoConfiguration.java` imports (4.4.x lacks three Meilisearch imports main has — keep 4.4.x's set and add the Resilience4j/`Qualifier` imports) and in `docs/consumer-manual.md`.

- [ ] **Step 3: Rewrite the version in the consumer-manual heading for this line**

The "Upgrading past …" entry added in Task 3 names a 4.5.x version; on this branch it must read `### Upgrading past 4.4.6 — GenericApiService has a circuit breaker` (v4.4.6 is the last 4.4.x tag without it — same convention as the #67 entry, `4.5.9` on `main` vs `4.4.5` here). Amend it into the Task 3 cherry-pick.

- [ ] **Step 4: Verify on the backport branch**

Run: `mvn clean install`
Expected: BUILD SUCCESS.
Run: `mvn -pl rama-spring-demo -am verify -Dgroups=issue-68`
Expected: the same 22 tests, TC-68-01 … 22, all green.

- [ ] **Step 5: Hand back for push/merge requests**

Report both branch names and their head SHAs. Push and open the merge requests (`68-generic-api-circuit-breaker` → `main`, then `fix/68-generic-api-circuit-breaker-4.4.x` → `release/4.4.x`) only after the user says so.
