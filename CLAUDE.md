# CLAUDE.md

This file provides guidance to Claude Code when working with the rama-spring-starter repository.

## Commands

### Build
```bash
mvn clean install              # Build and install to local Maven cache
mvn compile                    # Compile only
mvn -DskipTests verify         # Verify without tests
```

### Testing
```bash
mvn test                       # Run all tests
mvn test -pl rama-spring-core  # Run tests for core module only
mvn -pl rama-spring-demo -am verify -Dgroups=issue-67   # Run one GitLab issue's tests (see Tests)
```

### Publishing
Publishing happens via GitHub Actions on tag push. See docs/publishing.md.

## Architecture

**Reusable Spring Boot 4.0.3 starter** for the Rama healthcare platform. Multi-module Maven project under `org.rama` package.

### Demo module
```bash
mvn -pl rama-spring-demo spring-boot:run            # Run the demo app locally (GraphiQL at :8080)
mvn -pl rama-spring-demo -am verify                 # Run the demo's integration tests
```

### Modules
- `rama-spring-core` -- Runtime code: entities, repositories, services, utilities
- `rama-spring-autoconfigure` -- Spring Boot auto-configuration, properties, bean wiring
- `rama-spring-boot-starter` -- Consumer-facing dependency bundle (includes full Spring stack)
- `rama-spring-demo` -- Reference consumer app + end-to-end integration tests (not published)

### Key Packages (`org.rama.*`)
- `entity` -- Base types (`Auditable`, `StatusCode`, `Response`), domain entities (`api`, `asset`, `master`, `security`, `system`)
- `event` -- Entity lifecycle events: `EntityCreated`, `EntityUpdated`, `IEntityEvent`; triggered via `@EntityEvent` annotation
- `repository` -- `BaseRepository<T,ID>`, `SoftDeleteRepository`, domain repositories
- `service` -- `GenericEntityService`, `GenericApiService`, `StorageService`, `RevisionService`, `EntityEventService`, `TransactionRunnerService`, `CertificateService`, `VaultService`
- `service.document` -- Document processing: `PdfService`, `BarcodeService`, `ImageService`, `AbstractSignService`
- `service.document.template` -- DOCX template processing: `DocxTemplateProcessor`, `ReplacementProcessor`
- `service.document.replacement` -- `ReplacementObjectHook`, `ReplacementStringHook`, `ReplacementHooks`
- `service.document.transformers` -- `ReplacementTransformer`
- `service.document.printTemplate` -- `TemplatePreprocessor`
- `ftp` -- FTP integration: `FtpService`, `FtpConnection`, `FtpConnectionManager`, `FtpProperties`
- `security` -- API key authentication: `ApiKeyService`, `ApiKeyAuthFilter`, `ApiKey` entity
- `mongo` -- MongoDB sync: `IndexAwareMongoTemplate`, `MongoSyncService`, listeners
- `meilisearch` -- Meilisearch sync: `MeilisearchService`, listeners, mappers
- `util` -- Shared utilities: `DateTimeUtil`, `EncryptionUtil`, `QueryUtil`, `NumberUtil`, etc.
- `autoconfigure` -- `RamaStarterAutoConfiguration`, `RamaStarterSecurityAutoConfiguration`, `RamaStarterProperties`

### Entity Pattern
Every JPA entity implements `Auditable` and embeds `UserstampField` + `TimestampField`. Use `@Data @NoArgsConstructor` from Lombok. Use `StatusCode` enum for lifecycle state.

### Repository Pattern
All repositories extend `BaseRepository<T, ID>`. Add `SoftDeleteRepository` for soft-delete with `withoutTerminated()`. Add `QuerydslPredicateExecutor` for filtering.

### Global Hibernate Listener Pattern
All global Hibernate event listeners (revision, mongo sync, meilisearch) follow the same pattern:
- **Listener** handles `TransactionSynchronization.afterCommit` directly (not the service)
- **Listener** extracts data from the Hibernate event, then calls the service's `@Async @Transactional` method through the Spring proxy
- **Service** provides data extraction helpers and the `@Async @Transactional` save/sync method
- `requiresPostCommitHandling()` returns `false` — the listener manages post-commit via Spring's `TransactionSynchronizationManager`

This avoids self-invocation in the service (calling `this.method()` bypasses the CGLIB proxy, so `@Async` and `@Transactional` would not activate).

### Auto-Configuration
Most beans are registered with `@ConditionalOnMissingBean`. Consumer applications can override any starter bean.

**Never put a bean-inspecting condition on a nested `@Configuration`.** `@ConditionalOnBean` and
`@ConditionalOnMissingBean` are `REGISTER_BEAN`-phase conditions. `ConfigurationClassParser` calls
`processMemberClasses` at the top of `doProcessConfigurationClass` but only records the class itself
afterwards, so a nested member configuration is evaluated *ahead* of the `@Bean` methods around it —
against a bean factory that may not hold the definitions it is asking about. When that happens the
whole class is skipped: every bean in it vanishes with no error, no warning and no log line. This cost
us `@IdempotentMutation` silently guarding nothing in production (starter#46).

The rule covers the **whole nested class, its `@Bean` methods included** — not just the class-level
annotation. starter#47 was the same defect one level down: after #46 removed the class-level condition,
two `@ConditionalOnBean(Scheduler.class)` gates on `@Bean` methods *inside* that nested class still
never matched, so the idempotency cleanup job was never scheduled and `system_request_dedup` grew
without bound. `@AutoConfiguration(afterName = ...)` did not save it — the condition runs before the
ordering applies. Moving a condition from the nested class onto its own `@Bean` methods is not a fix.

So: inside a nested member `@Configuration`, use only `PARSE_CONFIGURATION`-phase conditions —
`@ConditionalOnProperty`, `@ConditionalOnClass`, or a custom `ConfigurationCondition` that declares the
phase (see `RamaIdempotencyCorsAutoConfiguration.OnAugmenterEligible`). Note `@ConditionalOnMissingBean`
is the same `REGISTER_BEAN` phase as `@ConditionalOnBean` and fails the other way — matching too eagerly
and shadowing a consumer's override.

Anything that must inspect the bean factory belongs on a `@Bean` method of a **top-level**
auto-configuration. When the bean being waited on is registered by the *consumer* — any
`org.rama.repository.*` repository, which only ever arrives via their
`@EnableJpaRepositories(basePackages = {..., "org.rama.repository"})` — prefer `ObjectProvider` over a
condition, and fail loudly rather than backing off silently. `@AutoConfiguration(afterName = ...)` does
not help there either: it orders auto-configurations against each other, and a consumer's registrar is
not one.

The same "too early to see it" trap catches **`@PropertySource` on an auto-configuration**. A
`@PropertySource` only reaches the `Environment` when its configuration class is *parsed*, so it is
invisible to every `PARSE_CONFIGURATION`-phase condition that runs earlier — including Boot's own.
`spring.quartz.job-store-type=jdbc` used to ride on `@PropertySource` here and was never seen by
`QuartzAutoConfiguration.JdbcStoreTypeConfiguration`'s `@ConditionalOnProperty`, so Quartz silently
fell back to `RAMJobStore` and then died on the clustered `jobStore.*` defaults from the same file
(those *do* arrive in time — `QuartzProperties` binds at bean-creation). `afterName` made it worse,
not better. Default properties belong in an `EnvironmentPostProcessor` registered in
`META-INF/spring.factories`, added with `addLast` so consumers still win. See
`RamaQuartzDefaultsEnvironmentPostProcessor` and starter#49. Its sibling
`RamaQuartzDriverDelegateAutoConfiguration` shows the other half of the split: choosing the Quartz
driver delegate needs the live `DataSource`, so it is a `SchedulerFactoryBeanCustomizer` on a
top-level auto-configuration, reading `DatabaseMetaData` rather than string-matching a URL that may
not be in the environment. Two different lifecycle phases, deliberately.

**Databases.** H2, MySQL/MariaDB, PostgreSQL and SQL Server are all supported, and the demo's
integration suite runs green on all four (`-Dspring.profiles.active=<engine>`). Read
`docs/multi-database.md` before touching a changelog. Column types live in **one** file,
`db/changelog/_dbms-types.yaml`, included as the first entry of `rama-spring-starter-master.yaml` —
never inline a `<property>` block into an individual changelog again. Liquibase keeps the **first**
definition of a property valid for the running database and discards later ones, which bites twice:
inside the file, every `dbms:`-scoped override must precede the unscoped default or it is dead code
with no warning; and across files, parameters are global to the run, so an early changelog with the
wrong order poisons the parameter for everything parsed after it — a consumer's own correct
definitions included. Consumers should include `_dbms-types.yaml` at the top of their master
changelog, ahead of the starter's. `${clobType}` must resolve to an N-type on SQL Server because
eight starter entities annotate the matching field `@Nationalized` — a `varchar` column read
through a nationalized mapping fails with *"The conversion from varchar to NCHAR is unsupported."*
Any changeset using `${clobType}` or `${timestampType}` needs `validCheckSum: ANY`: the resolved
value is part of the checksum. See starter#48.

Jackson mappers are framed in the JVM default time zone, not Jackson's built-in UTC default. Every starter service injects **Boot's managed `JsonMapper`** (`jacksonJsonMapper`), framed via the `ramaStarterTimeZoneCustomizer` bean; the static mappers in `JsonConverter` and `JsonEncryptConverter` are framed the same way. `CanonicalJson` is deliberately pinned to UTC so idempotency hashes stay stable across deployments. `spring.jackson.time-zone` overrides the default — the starter's customizer is ordered `HIGHEST_PRECEDENCE` so Boot's own customizer runs after it and wins. Note `ramaStarterObjectMapper` is a fallback that does **not** register when Boot's Jackson auto-config is present; override `JsonMapper` to replace what the services use. See starter#39.

**Feature flags** (all prefixed with `rama.`, default `true`):
- `rama.jpa.enabled` -- JPA entity scanning
- `rama.static-values.enabled` -- Static value resolver
- `rama.revision.enabled` -- Revision/audit trail
- `rama.mongo.enabled` -- MongoDB sync
- `rama.mongo.deferred-indexes-enabled` -- MongoDB deferred index creation. When on, `IndexAwareMongoTemplate` is registered `@Primary` so all Mongo access is tracked; `DeferredIndexManager` runs its own flush thread (no consumer `@EnableScheduling` needed)
- `rama.mongo.deferred-index-threshold` -- Cumulative uses of a field-set before its index is created (default `100`)
- `rama.mongo.deferred-index-flush-interval` -- How often accumulated usage is examined (default `10m`; `0` disables the flush)
- `rama.meilisearch.enabled` -- Meilisearch sync
- `rama.meilisearch.initialize-indexes` -- Meilisearch index auto-initialization
- `rama.graphql.enabled` -- GraphQL scalars and directives
- `rama.liquibase.enabled` -- Starter fallback Liquibase migrations. The starter's `ramaStarterLiquibase` bean is guarded with `@ConditionalOnMissingBean(SpringLiquibase.class)` and only runs when no Spring Boot `liquibase` bean exists. When `spring.liquibase.change-log` is set, Spring Boot's default runs the consumer's master changelog (which must `<include>` `rama-spring-starter-master.yaml` and optionally `rama-spring-quartz.changelog.xml`). Set to `false` to disable the fallback entirely
- `rama.liquibase.change-log` -- Changelog path for the fallback bean (default: `classpath:/db/changelog/rama-spring-starter-master.yaml`). Only used when the fallback bean is active
- `rama.ftp.enabled` -- FTP connection manager (default `false`)
- `rama.security.api-key.enabled` -- API key authentication filter

**Outbound API client** (`GenericApiService.callApi`, prefixed `rama.api.`):
- `rama.api.connect-timeout` -- TCP connect timeout for outbound API calls (default `3s`)
- `rama.api.response-timeout` -- maximum interval between network reads of the response (default `15s`). This is not a total deadline: an upstream that keeps trickling data can run past it, and the wait for a pooled connection is limited separately by Reactor Netty's pending-acquire timeout (`45s` by default). These bound the `WebClient` used by `callApi` (via a cloned builder + Reactor Netty connector, so the shared `WebClient.Builder` other beans build from is untouched) so a silent upstream aborts instead of blocking the calling thread — and holding a DB connection — indefinitely. A connector set on a consumer's `WebClient.Builder` is replaced on that clone, so `callApi` does not use it. `callApi` also emits a structured INFO latency line per call (`apiId`, `method`, `host`, `status`, `durationMs`, `outcome`) so an incident can pin the slow backend directly; `durationMs` covers the outbound call only, not the DB lookups before it. See starter#66
- `rama.api.circuit-breaker.*` -- per-api-id circuit breaker for `callApi` (Resilience4j, version from the Spring Cloud BOM). One breaker per api id, named by the id: after enough calls get **no answer** (connect failure, connection reset, or the response timeout — before or after the headers, so classify by **cause chain**: a mid-body timeout surfaces as a `WebClientResponseException` carrying the 2xx status; a `WebClientRequestException` alone is not enough, since WebClient wraps caller-side errors such as a CR/LF header value in it too, and any `CodecException` in the chain means the upstream answered) or answer **slowly**, `callApi` for that id returns at once without calling upstream until the cool-down ends and probe calls succeed. **HTTP status never counts** — consumers use 5xx for business answers (ramaservice's DOPA 502 "not found", X-ray 503 "feature off"), so an answer of any status is recorded as a success; its duration still feeds the slow-call rule. The permission is taken only after the request is prepared (a bad URL never counts) and every permission ends in exactly one of `onSuccess` / `onError` / `releasePermission`, or a half-open breaker wedges. A rejected call behaves like a failed one — `Optional.empty()`, or `IllegalStateException` caused by `CallNotPermittedException` with `throwError=true` — and logs the latency line with `outcome=rejected durationMs=0`, no ERROR line; opening logs WARN `Circuit breaker for API [<id>] CLOSED -> OPEN`. Properties and defaults: `enabled` (`true`), `failure-rate-threshold` (`50`), `slow-call-duration-threshold` (unset → `rama.api.response-timeout`; a timeout of `0` means nothing is slow), `slow-call-rate-threshold` (`50`), `sliding-window-size` (`20`, count-based), `minimum-number-of-calls` (`10`), `wait-duration-in-open-state` (`30s`), `permitted-number-of-calls-in-half-open-state` (`3`). The registry bean is `ramaApiCircuitBreakerRegistry`, `@Bean(defaultCandidate = false)` so a consumer's own `CircuitBreakerRegistry` is neither shadowed nor made ambiguous; a consumer bean with that name replaces it, and `enabled=false` wins even over that. The 6-arg `GenericApiService` constructor has no breaker. See starter#68

**Quartz properties** (Spring Boot, not `rama.` prefix):
- There is **no `spring.quartz.enabled`**. It is not a Spring Boot property (grep the 4.0.3
  configuration metadata) and the starter does not implement one, so setting it does nothing. To
  turn Quartz off, exclude the auto-configuration:
  `spring.autoconfigure.exclude=org.springframework.boot.quartz.autoconfigure.QuartzAutoConfiguration`
  — `SchedulerController` and `QuartzService` then back off with the `Scheduler` bean. For a
  scheduler without a database, `spring.quartz.job-store-type=memory` now works (starter#49).
- `spring.quartz.job-store-type` -- `jdbc` by default, contributed by
  `RamaQuartzDefaultsEnvironmentPostProcessor`. Quartz schema (QRTZ_*) is NOT auto-created by the
  starter — consumers using the JDBC job store should `<include>`
  `db/changelog/rama-spring-quartz.changelog.xml` in their master changelog
- `rama.quartz.apply-defaults` -- set `false` to contribute no Quartz defaults at all
- The starter provides sensible defaults via `rama-quartz-defaults.properties`: JDBC job-store, clustered mode, `QRTZ_` table prefix, 5 threads. Consumers can override any of these in their `application.properties`
- `SchedulerController` is conditionally loaded only when `QuartzService` bean exists (which requires a `Scheduler` bean from Quartz auto-config)

**Connection/service properties** (no `rama.` prefix):
- `meilisearch.host`, `meilisearch.master-key` -- Meilisearch connection
- `minio.endpoint`, `minio.access-key`, `minio.secret-key` -- MinIO connection
- `encrypt.key` -- AES encryption key
- `document.*` -- Document processing (Gotenberg server, patterns)
- `app.file-storage-path`, `app.file-storage-location` -- File storage config
- `rama.ftp.host`, `rama.ftp.port`, `rama.ftp.username`, `rama.ftp.password` -- FTP connection

### Encryption
`EncryptionUtil` provides AES/CBC encryption. Used directly by `Encrypt` and `JsonEncryptConverter` JPA converters. Key set via `encrypt.key` property.

## Code Patterns

- Use Lombok (`@Data`, `@NoArgsConstructor`, `@Builder`, `@RequiredArgsConstructor`) for all entities and DTOs
- GraphQL controllers use `@Controller` (not `@RestController`) with `@MutationMapping`/`@QueryMapping`
- Mutations delegate to `GenericEntityService.createEntity()` / `updateEntity()` / `deleteEntity()`
- Use `@EntityEvent` annotation on entities to auto-publish `EntityCreated` / `EntityUpdated` events via `EntityEventService`
- API key authentication via `ApiKeyAuthFilter` — keys stored in `api_key` table, validated by `ApiKeyService`
- Liquibase migrations in `rama-spring-autoconfigure/src/main/resources/db/changelog/`
- Tests use JUnit 5 with `@Tag("unit")` or `@Tag("integration")` — see [Tests](#tests)

### Tests

Tests are split into two types by JUnit 5 tag, and the type decides the module and the file name:

- **Unit — `@Tag("unit")`**: `rama-spring-core/src/test/java/org/rama/` (plus a few in
  `rama-spring-demo/src/test/java/` that need no context), named `*Test.java`, run by Surefire in
  `mvn test`. Use for one class in isolation, with no Spring context or database; mock its
  dependencies with Mockito (`@ExtendWith(MockitoExtension.class)`).
- **Integration — `@Tag("integration")`**: `rama-spring-demo/src/test/java/` (`org.rama.demo.*`, and
  `com.example.consumer` for a consumer-shaped application root), named `*IT.java`, run by Failsafe in
  `mvn verify`. A full `@SpringBootTest` against H2, or another engine with
  `-Dspring.profiles.active=<engine>`. Use for anything that needs the auto-configuration, JPA and
  transactions, an AOP proxy, or the GraphQL endpoint.

Tests written for a GitLab issue also carry `@Tag("issue-<number>")`, e.g. `@Tag("issue-67")` — on each
test method, or on the class when the whole class is for that issue — so the issue's tests can be run
and reported with `-Dgroups=issue-67`.

Every test method added for an issue also gets its own Test case ID tag, `@Tag("TC-<issue>-<nn>")`
(e.g. `@Tag("TC-67-01")`), auto-incremented from 01 per issue across unit and integration tests together
— one sequence across `rama-spring-core` and `rama-spring-demo` — never reused or renumbered. It always
goes on the method, even when `issue-<number>` is on the class. The ID is used to match the test to the
issue's test report.

- The number is this repository's issue (`ramacare/backend/rama-spring-starter`, the `#N` in commit
  titles and in references like starter#64), never a consumer's. A starter test written because of a
  consumer's issue takes the starter issue that tracks the fix.
- Tag only tests added for the issue. An existing test that is merely adapted to a changed API keeps
  the tags it had; a test whose assertion is rewritten for the issue's new behaviour gets tagged.
- A backport carries the tags unchanged, so one `TC-<issue>-<nn>` identifies the same test on `main`,
  `release/4.4.x` and `release/4.3.x`.

`-Dgroups` reaches Surefire and Failsafe alike, so one command runs an issue's unit and integration
tests together; a module with no matching test is skipped, not failed:

```bash
mvn -pl rama-spring-demo -am verify -Dgroups=issue-67        # every test for #67
mvn -pl rama-spring-demo -am verify -Dgroups=TC-67-21        # one test case
```
