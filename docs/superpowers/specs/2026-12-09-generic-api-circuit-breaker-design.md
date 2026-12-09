# GenericApiService Circuit Breaker — Design

**Date:** 2026-12-09
**Status:** Approved 2026-12-09; implemented on `68-generic-api-circuit-breaker`, backported on `fix/68-generic-api-circuit-breaker-4.4.x`
**Issue:** starter#68 (follows #66)

## Intent

`ramaservice` calls endpoints on `legacyapi` through `GenericApiService.callApi`. When the source
behind one of those endpoints misbehaves, every call to that endpoint waits the full
`rama.api.response-timeout` (15s) before failing. While it waits, the calling `ramaservice` thread
holds its request thread and usually a DB connection (`callApi` is blocking, `.block()`). Under load
the Hikari pool drains and unrelated screens slow down with it — the same failure mode #66 bounded
but did not remove: #66 made each bad call end after 15s; it did not stop the next hundred calls
from each waiting 15s too.

In the incident only **some** `legacyapi` endpoints were slow; the rest were healthy.

## Goal

After an endpoint has failed or been slow often enough, `callApi` for **that apiId** answers
immediately without calling upstream, for a cool-down period, then lets a few probe calls through to
see whether the source has recovered.

## Goals

- One circuit breaker per `apiId` (one row of the `api` table). A broken endpoint is cut off on its
  own; other endpoints on the same host keep working.
- A rejected call behaves exactly like a failed call does today, so `ramaservice` needs no code
  change:
  - `throwError=false` → `Optional.empty()`
  - `throwError=true` → `IllegalStateException("Error calling API <id>", cause)` where `cause` is
    Resilience4j's `CallNotPermittedException`
- Rejections and state changes are visible in the logs.
- On by default (the starter's feature-flag convention), tunable and switchable through
  `rama.api.circuit-breaker.*`.

## Non-goals

- Retry of failed calls.
- A bulkhead / per-apiId concurrency limit. The calls made before the breaker opens still each wait
  up to 15s; capping how many may wait at once is a possible follow-up.
- Fallback data (cache, stale response).
- Per-apiId thresholds. One configuration applies to every apiId.
- Changing `rama.api.response-timeout` / `connect-timeout` defaults.
- Metrics/Micrometer export, actuator endpoints.
- Breaker state shared across instances. Each JVM (each `ramaservice` replica) keeps its own.
- Changing thresholds at runtime.

## Anti-goals (would be a failure even if it "works")

- **Cutting off a healthy endpoint.** Any HTTP answer that arrives in time — 4xx *or* 5xx — means
  upstream is alive and must never count against it. Real consumers use 5xx as ordinary business
  answers: `ramaservice`'s `DGAService.searchDopa` reads a **502** with body `[00404] HTTP 404 Not Found`
  as "citizen not found", and `XrayLegacyService` reads a **503** as "feature off" and translates
  the `WebClientResponseException` into a user-facing message. Counting those would cut DOPA lookups
  for everyone after a run of not-found searches, and replace X-ray's "feature off" with a generic
  error. An endpoint that is merely slow-but-normal (e.g. a report that takes 12s) must not trip
  under the default settings either.
- **Requiring consumer code changes** to keep today's behaviour.
- **Breaking consumers that construct `GenericApiService` directly** (#66 already did this once by
  removing the 4-arg constructor).
- **Leaking into other WebClient users** (e.g. `PdfService`) — the breaker lives inside
  `GenericApiService` only.

## Constraints

- Spring Boot 4.0.3, Java 17, Spring Cloud BOM `2025.1.1` (already imported in the parent POM's
  `dependencyManagement`). That BOM imports `spring-cloud-circuitbreaker-dependencies` 5.0.1, which
  imports `resilience4j-bom` **2.3.0** — so `io.github.resilience4j:resilience4j-circuitbreaker`
  needs no explicit version.
- CLAUDE.md auto-configuration rules: bean-inspecting conditions (`@ConditionalOnMissingBean`) only
  on `@Bean` methods of a **top-level** auto-configuration, never on a nested `@Configuration`.
- Test conventions: `@Tag("unit")` / `@Tag("integration")`, plus `@Tag("issue-68")` and per-method
  `@Tag("TC-68-<nn>")` numbered from 01 across both modules.
- `release/4.4.x` has #66 and the same Boot/Cloud/Java versions, so a backport there is mechanical;
  `release/4.3.x` does not have #66.

## Approaches considered

| | Approach | Trade-off |
|---|---|---|
| **A (chosen)** | Resilience4j `CircuitBreaker` used directly inside `GenericApiService` | One small dependency (`resilience4j-circuitbreaker`, no transitive deps beyond slf4j). The service acquires permission and reports outcomes itself, so it decides exactly what counts as a failure (only "no answer" or "too slow") and keeps the existing structured log line. Mature sliding-window, slow-call and half-open logic. |
| B | Spring Cloud CircuitBreaker (`spring-cloud-starter-circuitbreaker-resilience4j`) | Extra abstraction plus its own auto-configuration in every consumer. Its Resilience4j factory turns on a **1s TimeLimiter by default** and runs the call on another thread pool — easy to ship a breaker that cuts normal 2–3s calls. Configuration lands under `resilience4j.*`, away from `rama.api.*`. |
| C | Hand-rolled breaker | No dependency, but a thread-safe state machine, sliding window and half-open handling written from scratch in a starter many services share. Not worth the risk. |

The user chose **A**.

## Design

### Dependency

`rama-spring-core/pom.xml`: add `io.github.resilience4j:resilience4j-circuitbreaker`, **not**
optional (its types appear in `GenericApiService`'s constructor). Version from the BOM.

### Configuration — `rama.api.circuit-breaker.*`

Nested under `RamaStarterProperties.Api` (field `circuitBreaker`):

| Property | Default | Meaning |
|---|---|---|
| `enabled` | `true` | `false` → no breaker at all; `callApi` behaves exactly as before this change. |
| `failure-rate-threshold` | `50` (%) | Open when this share of recorded calls in the window failed. |
| `slow-call-duration-threshold` | unset → follows `rama.api.response-timeout` (15s) | A call that takes longer than this counts as slow. Inheriting the timeout means a consumer that raises `response-timeout` for legitimately long endpoints does not start tripping them; a trickling upstream that drags a call past the timeout in total still counts. *(Builder-check call: a fixed 15s would penalise consumers who raised the timeout.)* |
| `slow-call-rate-threshold` | `50` (%) | Open when this share of calls in the window was slow. |
| `sliding-window-size` | `20` | Count-based window of the last N calls, per apiId. |
| `minimum-number-of-calls` | `10` | No decision before this many calls — a couple of transient failures cannot trip a quiet endpoint. |
| `wait-duration-in-open-state` | `30s` | Cool-down before probing. |
| `permitted-number-of-calls-in-half-open-state` | `3` | Probe calls allowed through; all others are still rejected while probing. |

Automatic open→half-open transition stays **off** (Resilience4j default): the first call after the
cool-down moves the breaker to half-open, so no background thread is needed.

### Auto-configuration (`RamaStarterAutoConfiguration`, top-level)

- New bean `CircuitBreakerRegistry ramaApiCircuitBreakerRegistry(RamaStarterProperties)`:
  - `@ConditionalOnProperty(prefix = "rama.api.circuit-breaker", name = "enabled", havingValue = "true", matchIfMissing = true)`
  - `@ConditionalOnMissingBean(name = "ramaApiCircuitBreakerRegistry")` — matched **by name**, so a
    consumer that already has its own `CircuitBreakerRegistry` for unrelated work neither suppresses
    this one nor gets it overridden.
  - `@Bean(defaultCandidate = false)`, so it is only injected where asked for by name/qualifier and
    never makes a consumer's own by-type `CircuitBreakerRegistry` injection ambiguous.
  - Built with `CircuitBreakerRegistry.of(CircuitBreakerConfig...)` from the properties above.
- `genericApiService(...)` gains `@Qualifier("ramaApiCircuitBreakerRegistry") ObjectProvider<CircuitBreakerRegistry>`
  and passes `getIfAvailable()` (may be `null`). It also passes `null` when `enabled=false`, so the
  flag wins even if a consumer declared a registry under that name.

A consumer replaces the configuration entirely by declaring a bean named
`ramaApiCircuitBreakerRegistry`.

### `GenericApiService`

**Constructors.** Keep the existing public 6-arg constructor unchanged; it delegates to a new 7-arg
constructor with a `null` registry (no breaker). The 7-arg constructor takes a nullable
`CircuitBreakerRegistry` as its last parameter.

**Breaker scope.** One breaker per apiId: `registry.circuitBreaker(apiId)`. Created lazily on the
first call that reaches the HTTP stage, so unknown apiIds (which return early on
`apiRepository.findById`) never create entries. The registry is therefore bounded by the number of
rows in `api`.

**Where the breaker wraps.** Only the HTTP exchange. URI resolution, header-set lookup, content-type
parsing and `HttpMethod.valueOf` stay *outside*; a failure there is a configuration/data problem, not
an upstream one, and never touches the breaker. Permission is acquired immediately before the
`webClient` call, at the same point `startNanos` is restarted today.

**Flow inside `callApi`, after the request is prepared:**

1. `breaker == null` → current behaviour.
2. `!breaker.tryAcquirePermission()` → do not call upstream. Log the structured line with
   `outcome=rejected`, `status=null`, `durationMs=0` at INFO. Do **not** log the ERROR
   "API [...] failed" line (it would spam during an outage). Then:
   `throwError` → throw `IllegalStateException("Error calling API " + apiId, CallNotPermittedException.createCallNotPermittedException(breaker))`;
   otherwise return `Optional.empty()`.
3. Permission granted → perform the call, measure duration as today, then report exactly one outcome:
   - **No answer** (see below) → `breaker.onError(duration, NANOSECONDS, ex)`.
   - **Any HTTP answer** — 2xx/3xx, or a `WebClientResponseException` with any 4xx/5xx status whose
     cause chain is *not* a no-answer failure → `breaker.onSuccess(duration, NANOSECONDS)`.
     Resilience4j applies the slow-call threshold to this duration, so a 5xx (or 2xx) that only
     arrives after the threshold still counts as slow. A fast 5xx never counts.
   - Any other exception (e.g. decoding a 2xx body) → `breaker.releasePermission()` — neither success
     nor failure.

   Then continue with the existing success/failure handling, unchanged. Because a breaker can now
   only open on no-answer/slow calls, an open breaker replaces exactly the calls that would have
   ended in a timeout or I/O error — which today carry no `WebClientResponseException` either — so
   consumer code that inspects the response exception (DOPA, X-ray) sees no difference.

**No answer** (decision: the user chose "count only no-answer / slow", over "all 5xx" and
"configurable status set") means: the cause chain contains a timeout or connection-level I/O
failure (`ReadTimeoutException`, `TimeoutException`, `ConnectException`, `PrematureCloseException`,
or any other `IOException`) and **no** `CodecException`. *(Amended after the final review: a
`WebClientRequestException` alone is not enough — WebClient also wraps caller-side errors such as a
CR/LF header value in it — and a `CodecException` means the upstream answered with a body we could
not read, even when Jackson 2 puts an `IOException` under it.)* HTTP status codes play no part. The
builder must prove with a test that a `rama.api.response-timeout` expiry is classified as no answer
(it is the incident's exact failure). Classify by **cause chain**, not only by the top-level
type: a response timeout that fires after the headers arrived surfaces as a
`WebClientResponseException` carrying the 2xx status, with Reactor Netty's `ReadTimeoutException`
underneath — it must still count as a failure. Cover both the before-headers and mid-body cases in
tests.

The classification lives in `GenericApiService`, not in the registry's `recordException` predicate,
so a consumer-supplied registry still gets correct 4xx/5xx handling. (Resilience4j still applies any
`recordException`/`ignoreException` predicates the consumer configured on top.)

**State-change logging.** For every breaker the registry creates, subscribe to
`onStateTransition`: transition into `OPEN` (and `HALF_OPEN → OPEN`) at WARN, others at INFO, with
the apiId and from/to states, e.g.
`Circuit breaker for API [legacy-lab-result] CLOSED -> OPEN (failureRate=60.0%, slowCallRate=0.0%)`.
Hook it via `registry.getEventPublisher().onEntryAdded(...)` in the constructor, and also attach it
to any breakers already in the registry (`registry.getAllCircuitBreakers()`), so it applies to a
consumer-supplied registry too.

**Exactly one outcome per permission.** Structure the call so every acquired permission ends in
exactly one of `onSuccess` / `onError` / `releasePermission`, including on an unexpected `Throwable`
(e.g. a `finally` guard). A leaked permission in half-open would leave the breaker stuck rejecting
every call.

### Logging summary

| Situation | Lines |
|---|---|
| Success | `API call ... outcome=success` (unchanged) |
| Failure (call made) | `API call ... outcome=failure` + ERROR `API [...] failed ...` (unchanged) |
| Rejected by open breaker | `API call ... outcome=rejected durationMs=0` only |
| Breaker opens | WARN state-transition line |
| Breaker half-opens / closes | INFO state-transition line |

## Tests

Unit tests in `rama-spring-core` (extend the `HttpServer`-based setup in `GenericApiServiceTest`, or a
sibling `GenericApiServiceCircuitBreakerTest`), using millisecond timeouts and a small window
(e.g. size 4, minimum 4, wait 200ms) so the suite stays fast. Count upstream hits on the server to
prove a rejected call never reaches it.

1. Response timeouts (before headers) on one apiId open its breaker; the next call returns
   `Optional.empty()` immediately and the upstream hit count does not change.
2. While open, `throwError=true` throws `IllegalStateException` whose cause is `CallNotPermittedException`.
3. Connection refused (no server on the port) opens the breaker.
4. A response timeout that fires mid-body (headers 200 sent, body stalls) counts as no answer.
5. Fast 4xx and fast 5xx (incl. 502 and 503 with a body) never open the breaker, however many; with
   `throwError=true` the caller still finds the original `WebClientResponseException` in the cause
   chain.
6. Successful calls slower than `slow-call-duration-threshold` open the breaker.
7. A 5xx that arrives after `slow-call-duration-threshold` counts as slow.
8. `slow-call-duration-threshold` unset → the breaker's threshold equals `response-timeout`.
9. Isolation: apiA open, apiB (same host) is still called and succeeds.
10. Half-open: after the wait, successful probes close the breaker; a failed probe re-opens it.
11. A failure before the HTTP call (bad URL / invalid method) does not count toward the breaker.
12. 6-arg constructor / `null` registry: never rejects, behaviour identical to today.
13. Rejected call logs `outcome=rejected` and no ERROR line; opening logs a WARN transition naming the apiId.

Integration tests in `rama-spring-demo`:

14. Each `rama.api.circuit-breaker.*` property lands on its own setting of the registry's config
    (same style as `GenericApiTimeoutBindingIT`).
15. `rama.api.circuit-breaker.enabled=false` → no `ramaApiCircuitBreakerRegistry` bean and calls keep
    reaching upstream after repeated failures.
16. A consumer bean named `ramaApiCircuitBreakerRegistry` replaces the starter's; a consumer's
    unrelated, differently named `CircuitBreakerRegistry` does not, and by-type injection of the
    consumer's registry stays unambiguous.

All carry `issue-68` and `TC-68-01..` once the issue number exists.

## Docs

- `CLAUDE.md` — "Outbound API client" section: the breaker, its properties, rejected-call behaviour,
  per-apiId scope, the override bean name.
- `docs/consumer-manual.md` — consumer-facing section: what callers see when a breaker is open, how to
  tune or disable, log lines to search for during an incident.
- `docs/extension-points.md` — overriding `ramaApiCircuitBreakerRegistry`.

## Delivery

Production `ramaservice` runs **`release/4.4.x`** (user, 2026-12-09). Same flow as #64/#66/#67:

1. Build on `main` as `68-generic-api-circuit-breaker` → merge request into `main`.
2. Backport on `fix/68-generic-api-circuit-breaker-4.4.x`, cut from `release/4.4.x`, by
   `git cherry-pick -x` of the feature commits → merge request into `release/4.4.x` → next 4.4.x tag
   (after v4.4.6) for `ramaservice`.

The files this touches are identical on both lines except `RamaStarterAutoConfiguration` (differs
only in Meilisearch beans, far from `genericApiService`) and the version numbers in
`docs/consumer-manual.md`'s "Upgrading past …" headings, which the backport rewrites for 4.4.x. Tests
keep the same `issue-68` / `TC-68-nn` tags on both lines. 4.3.x is out of scope (it lacks #66).

`ramaservice` picks it up by upgrading the starter — no code change; it can disable with
`rama.api.circuit-breaker.enabled=false`.

## Calls made by the author (not decided by the user)

- Default thresholds in the configuration table (window 20, minimum 10, 50% / 50%, 30s open, 3 probes).
- On by default.
- `slow-call-duration-threshold` inherits `response-timeout` when unset.
- Rejected calls throw `IllegalStateException` caused by `CallNotPermittedException` (no new exception type).
- Rejected calls log at INFO with `outcome=rejected`, no ERROR line.
- Registry bean `defaultCandidate = false`, overridable by name.
- Keep the 6-arg constructor (no breaker) for direct constructors.

## Left to the builder

- Name of the nested properties class (avoid clashing with Resilience4j's `CircuitBreaker` in
  imports).
- Exact wording of log lines beyond the fields listed.
- Whether the new tests extend `GenericApiServiceTest` or live in a sibling class.
- Javadoc on the new constructor and properties.
