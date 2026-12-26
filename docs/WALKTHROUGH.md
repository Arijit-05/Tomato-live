# Tomato Live — Walkthrough

## Phase 0: Scaffold, `/health`, `/docs`, error format, Docker Compose

### What was built (file by file)
- `pom.xml` — Maven project configuration using Spring Boot `4.1.4`, Java `25`, Spring Web MVC, Bean Validation, `springdoc-openapi-starter-webmvc-ui` (`3.0.1`), and `spring-boot-starter-webmvc-test`.
- `mvnw` & `.mvn/wrapper/maven-wrapper.properties` — Maven Wrapper so anyone (and Docker) can build with `./mvnw` without installing Maven globally.
- `src/main/resources/application.yml` — Configures server port (`${PORT:8080}`) and Swagger UI at `/docs`.
- `src/main/java/com/tomatolive/TomatoLiveApplication.java` — Main Spring Boot entry point.
- `src/main/java/com/tomatolive/shared/HealthController.java` — Exposes `GET /health` returning `{"status":"ok"}` without touching Postgres.
- `src/main/java/com/tomatolive/shared/OpenApiConfig.java` — Configures OpenAPI metadata and JWT `bearerAuth` security scheme for `/docs`.
- `src/main/java/com/tomatolive/shared/ApiException.java` — Base runtime exception carrying HTTP status, error code, message, and details.
- `src/main/java/com/tomatolive/shared/ErrorResponse.java` — Record defining the standard error envelope: `{"error":{"code":"...","message":"...","details":{}}}`.
- `src/main/java/com/tomatolive/shared/GlobalExceptionHandler.java` — `@RestControllerAdvice` converting `ApiException`, validation errors, 404s (`NoResourceFoundException`), and unexpected 500s into `ErrorResponse`.
- `src/test/java/com/tomatolive/shared/HealthControllerTest.java` — JUnit 5 + `MockMvc` tests for `/health`, 404 error format, and `/v3/api-docs`.
- `docker-compose.yml` — Local PostgreSQL 16 and Redis 7 (`--maxmemory-policy noeviction`) services.
- `Dockerfile` — Multi-stage build (JDK 25 build stage → JRE 25 runtime stage) tuned for Render's 512 MB RAM limit.
- `.gitignore` & `.env.example` — Keeps `.env` and build artifacts out of git while documenting required environment variables.

### How one request flows through it
1. A client sends `GET /health` (or an unknown route like `GET /api/does-not-exist`).
2. Spring's `DispatcherServlet` routes `/health` to `HealthController.health()`, which returns `{"status":"ok"}` as JSON (`200 OK`) without touching any database.
3. If the route does not exist, Spring throws `NoResourceFoundException`, which is caught by `GlobalExceptionHandler` (`@RestControllerAdvice`) and returned as `404` with `{"error":{"code":"NOT_FOUND","message":"...","details":{}}}`.

### Why this design, and one alternative rejected
- **Why:** Using a single `@RestControllerAdvice` (`GlobalExceptionHandler`) guarantees every error—including validation errors and 404s—uses the exact same JSON structure without duplicating try/catch blocks in controllers. Using a multi-stage `Dockerfile` keeps the final Render image small (JRE only, no compiler or Maven cache).
- **Alternative rejected:** Handling errors per-controller or relying on Spring Boot's default `/error` JSON (`timestamp`, `status`, `error`, `path`), which does not match the required `{"error":{"code","message","details"}}` contract.

### Verification commands & expected output
```bash
JAVA_HOME=/home/arijit/.jdks/openjdk-27.0.1.1 ./mvnw test
```
Expected: `Tests run: 3, Failures: 0, Errors: 0, Skipped: 0` and `BUILD SUCCESS`.

### 3 Interview Questions
1. **Why does `GET /health` avoid querying Postgres?**
   On free hosting (like Neon), Postgres sleeps when idle. If the platform's health check hits Postgres every few seconds, the database can never sleep and burns free compute hours.
2. **Why use `@RestControllerAdvice` instead of Spring Boot's default error page?**
   Spring Boot's default error response uses a different JSON shape (`timestamp`, `status`, `error`, `path`). `@RestControllerAdvice` intercepts all exceptions—including `404`s and validation failures—so every endpoint returns one consistent `{"error":{"code","message","details"}}` format.
3. **Why use a multi-stage `Dockerfile`?**
   The build stage needs the full JDK and Maven to compile the `.jar`, which is large. The second stage copies only the compiled `.jar` into a slim JRE image, saving memory and disk space on Render's 512 MB free tier.


---

## Phase 1: Database schema, auth and roles, eval hook

### What was built (file by file)
- `pom.xml` — Added `spring-boot-starter-jdbc`, `spring-boot-starter-flyway`, `flyway-database-postgresql`, `postgresql`, `spring-boot-starter-security`, `jjwt` (`0.13.0`), and `spring-security-test`.
- `src/main/resources/application.yml` — Configured `spring.config.import: optional:file:.env[.properties]` and HikariCP (`minimum-idle: 0`, `maximum-pool-size: 10`) so Neon Postgres can sleep when idle.
- `src/main/resources/db/migration/V1__init.sql` — Flyway migration creating `users`, `riders` (with `CHECK (active_count >= 0 AND active_count <= capacity)`), `orders`, `order_idempotency`, `order_events`, `payment_events`, and `dispatch_offers` (with partial unique indexes for one `PENDING` and one `ACCEPTED` offer per order).
- `src/main/java/com/tomatolive/auth/Role.java` & `AuthPrincipal.java` — Role enum (`customer`, `restaurant`, `rider`, `admin`) and authenticated user record.
- `src/main/java/com/tomatolive/auth/JwtService.java` — Issues and verifies HS256 JWT tokens (`24h` default, `60d` for eval actors).
- `src/main/java/com/tomatolive/auth/JwtAuthFilter.java` — Extracts `Authorization: Bearer <token>` (or `?token=` on `/track`) and populates Spring Security's context.
- `src/main/java/com/tomatolive/auth/SecurityConfig.java` — Stateless security filter chain, BCrypt `PasswordEncoder`, and JSON `401`/`403` error responses.
- `src/main/java/com/tomatolive/auth/AuthService.java`, `AuthController.java`, `AdminSeeder.java` — `POST /api/auth/register`, `POST /api/auth/login`, and startup admin seeding from `ADMIN_EMAIL`/`ADMIN_PASSWORD`.
- `src/main/java/com/tomatolive/eval/EvalService.java` & `EvalController.java` — `POST /api/eval/actors` (gated by `ENABLE_EVAL_HOOKS=true`), bulk-inserting actors with no password hashing, random 2 km coordinates, and 60-day JWTs.
- `src/test/java/com/tomatolive/auth/AuthAndEvalIntegrationTest.java` — Integration tests for register, login, admin self-register block, duplicate email, 401 on protected routes, and bulk eval actor creation.

### How one request flows through it
1. A client calls `POST /api/auth/register` with email, password, and role (`customer`).
2. `SecurityConfig` permits `/api/auth/register` without a JWT.
3. `AuthController` validates the JSON body with Bean Validation (`@Valid`) and calls `AuthService.register(...)`.
4. `AuthService` rejects `role=admin`, checks email uniqueness, hashes the password with BCrypt, inserts the row into `users` via `JdbcClient`, and returns `{id, email, role, token}`.
5. On subsequent requests (e.g., `GET /api/orders/:id`), `JwtAuthFilter` reads the `Authorization: Bearer <token>` header, verifies the signature via `JwtService`, and attaches the `AuthPrincipal` and `ROLE_CUSTOMER` authority so controllers can check both role and ownership.

### Why this design, and one alternative rejected
- **Why:** Using Flyway + plain SQL (`JdbcClient` / `JdbcTemplate`) keeps every SQL query, lock (`FOR UPDATE`), and constraint explicit with zero ORM overhead. Using `JdbcTemplate.batchUpdate` without BCrypt in `/api/eval/actors` lets us create hundreds of test actors in milliseconds.
- **Alternative rejected:** Using Spring Data JPA / Hibernate, which hides SQL queries, complicates explicit `SELECT ... FOR UPDATE SKIP LOCKED` locking, and adds startup memory overhead on a 512 MB Render instance.

### Verification commands & expected output
```bash
JAVA_HOME=/home/arijit/.jdks/openjdk-27.0.1.1 ./mvnw test
```
Expected: `Tests run: 5, Failures: 0, Errors: 0, Skipped: 0` and `BUILD SUCCESS`.

### 3 Interview Questions
1. **Why use `JdbcClient` + Flyway instead of JPA/Hibernate?**
   In a dispatch system with concurrent locks (`SELECT ... FOR UPDATE SKIP LOCKED`) and partial unique indexes, plain SQL gives us 100% visibility and control over every query and transaction, without JPA's hidden queries or memory overhead.
2. **Why does `POST /api/eval/actors` skip BCrypt password hashing and use batch inserts?**
   BCrypt is intentionally slow (~100 ms per hash). Creating 100 riders + 50 restaurants + 200 customers sequentially with BCrypt would take >30 seconds; batch SQL inserts without hashing finish in a fraction of a second.
3. **Why set Hikari `minimum-idle: 0`?**
   On Neon's free tier, the database auto-sleeps after inactivity. Keeping idle connections open (`minimum-idle > 0`) prevents Neon from sleeping or causes stale-connection errors.

---

## Phase 2: Orders, idempotency, state machine, payment webhook

### What was built (file by file)
- `src/main/java/com/tomatolive/orders/OrderStatus.java` & `PaymentStatus.java` — Enums for `PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED` / `CANCELLED` and `PENDING` / `PAID`.
- `src/main/java/com/tomatolive/orders/OrderResponse.java` — Order JSON DTO containing `id`, `status`, `total`, `payment_status`, `rider_id`, coordinates, and all lifecycle timestamps.
- `src/main/java/com/tomatolive/orders/OrderService.java` — Handles order creation with `Idempotency-Key` (SHA-256 request hash, atomic transaction, concurrent duplicate handling), ownership-checked retrieval, and `SELECT ... FOR UPDATE` state transitions with `order_events` audit rows and rider capacity release on `DELIVERED`/`CANCELLED`.
- `src/main/java/com/tomatolive/orders/OrderController.java` — Exposes `POST /api/orders`, `GET /api/orders/:id`, and `POST /api/orders/:id/status`.
- `src/main/java/com/tomatolive/payments/PaymentWebhookService.java` & `PaymentWebhookController.java` — Exposes `POST /api/payments/webhook`, verifying `X-Signature` (`t=...,v1=...`) over the raw body bytes with `MessageDigest.isEqual`, rejecting timestamps > 300s old, checking `amount == order.total`, and inserting `payment_events` idempotently in the same transaction as `payment_status = 'PAID'`.
- `src/test/java/com/tomatolive/orders/OrderAndPaymentIntegrationTest.java` — Integration tests for idempotency (missing key, replay, conflict, 5-thread concurrent race), webhook security (forged sig, stale timestamp, amount mismatch, duplicate event), and state machine/ownership rules.

### How one request flows through it
1. Customer calls `POST /api/orders` with `Idempotency-Key: abc-123`.
2. `OrderService` computes `total` from `items`, hashes the request body, and inside one transaction inserts into `orders`, `order_events` (`PLACED`), and `order_idempotency`. If a concurrent request with the same key commits first, `DuplicateKeyException` rolls back the duplicate order and returns the original order (or `422` if the body differs).
3. Payment provider calls `POST /api/payments/webhook`. `PaymentWebhookController` passes the raw `byte[]` body so `PaymentWebhookService` can verify the HMAC-SHA256 signature, insert the event ID into `payment_events`, and set `payment_status = 'PAID'`.
4. Restaurant calls `POST /api/orders/:id/status` with `{"status":"ACCEPTED"}`, which locks the order row (`FOR UPDATE`), verifies `payment_status == PAID`, updates `status` + `accepted_at`, and appends an `order_events` row.

### Why this design, and one alternative rejected
- **Why:** Writing `order_idempotency` in the same database transaction as `orders` guarantees we never create an orphan order without an idempotency record, even under concurrent retries. Reading `@RequestBody byte[]` in the webhook controller guarantees signature verification uses the exact wire bytes before JSON parsing.
- **Alternative rejected:** Checking idempotency in Redis before writing to Postgres, which can still create duplicate orders if two requests arrive simultaneously or if Redis restarts.

### Verification commands & expected output
```bash
JAVA_HOME=/home/arijit/.jdks/openjdk-27.0.1.1 ./mvnw test
```
Expected: `Tests run: 7, Failures: 0, Errors: 0, Skipped: 0` and `BUILD SUCCESS`.

### 3 Interview Questions
1. **Why must the payment webhook verify HMAC-SHA256 on the raw body bytes instead of re-serializing the parsed JSON?**
   Whitespace or key ordering changes during re-serialization would produce a different byte sequence and break the signature.
2. **Why use `MessageDigest.isEqual` instead of `String.equals` or `Arrays.equals`?**
   `MessageDigest.isEqual` runs in constant time, preventing timing side-channel attacks where an attacker guesses signature bytes by measuring response times.
3. **What happens if two identical `POST /api/orders` requests with the same `Idempotency-Key` arrive at the exact same millisecond?**
   Both insert their own `orders` row in separate transactions, then race on `order_idempotency`'s primary key `(customer_id, idempotency_key)`. One commits; the loser hits `DuplicateKeyException`, its transaction rolls back (leaving no orphan order), and it returns the winner's order.

---

## Phase 3: Rider locations and offline detection

### What was built (file by file)
- `pom.xml` — Added `spring-boot-starter-data-redis` (`StringRedisTemplate`).
- `src/main/java/com/tomatolive/TomatoLiveApplication.java` — Enabled `@EnableScheduling` and exposed a `Clock` bean (injectable for time-based tests).
- `src/main/resources/application.yml` — Added `rider.offline-timeout-ms` (`${RIDER_OFFLINE_TIMEOUT_MS:60000}`).
- `src/main/java/com/tomatolive/riders/RiderLocationService.java` — Handles `POST /api/riders/:id/location` using a single Redis pipeline (`GEOADD riders:geo`, `ZADD riders:lastseen`) and publishes `location` events to Redis Pub/Sub (`order:events:<orderId>`) for any active orders in `rider:active_orders:<riderId>` without querying Postgres.
- `src/main/java/com/tomatolive/riders/RiderController.java` — Exposes `POST /api/riders/:id/location` with `@DecimalMin`/`@DecimalMax` validation.
- `src/main/java/com/tomatolive/riders/RiderOfflineSweeper.java` — `@Scheduled(fixedDelay = 10_000)` job that finds riders silent for >60s in `riders:lastseen` and removes them from both `riders:geo` and `riders:lastseen` in one Redis pipeline.
- `src/test/java/com/tomatolive/riders/RiderLocationIntegrationTest.java` — Verifies ownership (`403`), validation (`400`), Redis `GEOADD` + `ZADD`, and offline rider removal after timeout.

### How one request flows through it
1. A rider sends `POST /api/riders/:id/location` with `{"lat":12.9716,"lng":77.5946}`.
2. `RiderLocationService` checks that the JWT belongs to that exact rider (`403` otherwise).
3. In **one Redis pipeline** (a single network round-trip), it runs `GEOADD riders:geo` and `ZADD riders:lastseen <nowMs>`.
4. It reads `rider:active_orders:<riderId>` from Redis and publishes a `location` event to each active order's pub/sub channel—touching zero Postgres connections.
5. Every 10 seconds, `RiderOfflineSweeper` queries `riders:lastseen` for scores older than `now - 60s` and removes them from both Redis sets in one pipeline.

### Why this design, and one alternative rejected
- **Why:** Writing GPS pings only to Redis in a single pipeline keeps location updates sub-millisecond and lets Neon Postgres sleep when there are no active orders.
- **Alternative rejected:** Writing every rider GPS ping to a Postgres `rider_locations` table, which would overload the small database connection pool (10 connections) and prevent Postgres from sleeping.

### Verification commands & expected output
```bash
JAVA_HOME=/home/arijit/.jdks/openjdk-27.0.1.1 ./mvnw test
```
Expected: `Tests run: 8, Failures: 0, Errors: 0, Skipped: 0` and `BUILD SUCCESS`.

### 3 Interview Questions
1. **Why use a Redis pipeline for `GEOADD` and `ZADD`?**
   Pipelining sends both commands in one network round-trip instead of two, cutting latency in half—important when 100+ riders ping every 5 seconds.
2. **What happens if the 10-second sweeper is delayed or crashes?**
   Dispatch also filters candidates by `riders:lastseen`, so stale riders are never offered orders even before the sweeper removes them.
3. **Why does `RiderLocationService` read active order IDs from Redis instead of Postgres?**
   So high-frequency location pings never touch Postgres, keeping the connection pool free and allowing Neon to sleep when idle.

---

## Phase 4: Dispatch worker, offers, accept, race tests

### What was built (file by file)
- `src/main/java/com/tomatolive/dispatch/DispatchQueue.java` — Redis sorted-set job queue (`dispatch:jobs`) with atomic Lua-script claiming (`ZRANGEBYSCORE` + `ZREM`), plus `dispatch:awaiting` set tracking unassigned `READY` orders.
- `src/main/java/com/tomatolive/dispatch/DispatchService.java` — Implements `GEOSEARCH` + `lastseen` filtering, round-robin offer rounds, `FOR UPDATE SKIP LOCKED` rider locking, `active_count + unexpired_pending < capacity` checks, delayed expiry jobs, strict-lock-order `acceptOffer` (order -> offer -> rider), idempotent repeat accept (`200`), expired offer rejection (`409 OFFER_EXPIRED`), 15s reconciler (zero Postgres queries when `dispatch:awaiting` is empty), and startup recovery.
- `src/main/java/com/tomatolive/dispatch/DispatchWorker.java` — `@Scheduled(fixedDelay = 500)` worker claiming due jobs via Lua and executing them on a bounded 4-thread pool, plus `@Scheduled(fixedDelay = 15_000)` reconciler and `ApplicationReadyEvent` recovery.
- `src/main/java/com/tomatolive/dispatch/OfferController.java` — Exposes `GET /api/riders/:id/offers` and `POST /api/riders/:id/offers/:offerId/accept`.
- `src/main/java/com/tomatolive/dispatch/AdminController.java` — Exposes `GET /api/admin/invariants` (`double_assignments` and `over_capacity_riders`).
- `src/main/java/com/tomatolive/orders/OrderService.java` — Added `TransactionSynchronizationManager.registerSynchronization` after-commit hooks to enqueue `DISPATCH:<orderId>` on `READY` and clean up Redis active-order keys on `DELIVERED`/`CANCELLED`.
- `src/test/java/com/tomatolive/dispatch/DispatchIntegrationTest.java` — Tests 50 parallel accepts of one offer, parallel dispatch capacity safety, offer expiry (`409 OFFER_EXPIRED`) + re-dispatch, and `GET /api/admin/invariants`.

### How one request flows through it
1. Restaurant marks an order `READY`; after the Postgres transaction commits, `OrderService` adds `DISPATCH:<orderId>` to `dispatch:jobs` and `orderId` to `dispatch:awaiting`.
2. `DispatchWorker` polls every 500 ms, claims due jobs atomically with a Lua script, and runs `DispatchService.processDispatch(orderId)` on a bounded thread pool.
3. `processDispatch` finds nearby online riders (`GEOSEARCH` + `lastseen`), skips riders already tried in the current round, locks the order (`FOR UPDATE`) and candidate rider (`FOR UPDATE SKIP LOCKED`), checks `active_count + pending < capacity`, inserts a `PENDING` offer (`expires_at = now + 30s`), and schedules an `EXPIRE` job.
4. Rider calls `POST /api/riders/:id/offers/:offerId/accept`. `acceptOffer` locks `order -> offer -> rider` in one transaction, atomically increments `active_count` (`WHERE active_count < capacity`), assigns `orders.rider_id`, marks the offer `ACCEPTED`, and updates Redis after commit.

### Why this design, and one alternative rejected
- **Why:** A Redis sorted set + Lua script gives us delayed jobs (retries and 30s expiries) with zero external queue broker, while Postgres `FOR UPDATE SKIP LOCKED` + partial unique indexes + `CHECK (active_count <= capacity)` mathematically prevent double assignments and over-capacity riders.
- **Alternative rejected:** Running dispatch synchronously inside `POST /api/orders/:id/status` (`READY`), which would block the restaurant's HTTP request and retry loop.

### Verification commands & expected output
```bash
JAVA_HOME=/home/arijit/.jdks/openjdk-27.0.1.1 ./mvnw clean test
```
Expected: `Tests run: 10, Failures: 0, Errors: 0, Skipped: 0` and `BUILD SUCCESS`.

### 3 Interview Questions
1. **Why does `acceptOffer` always lock `order`, then `offer`, then `rider`?**
   Consistent lock ordering prevents deadlocks when multiple transactions touch the same order, offer, and rider concurrently.
2. **Why does `tryCreateOffer` use `FOR UPDATE SKIP LOCKED` on `riders`?**
   If two dispatch worker threads try to offer different orders to the same rider simultaneously, `SKIP LOCKED` lets the second thread immediately skip to the next nearby rider instead of blocking.
3. **Why does the 15-second reconciler check `dispatch:awaiting` in Redis first?**
   When there are no active unassigned `READY` orders, `dispatch:awaiting` is empty, so the reconciler returns without touching Postgres—allowing Neon's free database to sleep.

---

## Phase 5: SSE tracking and ETA

### What was built (file by file)
- `src/main/java/com/tomatolive/tracking/EtaCalculator.java` — Haversine distance * 1.3 road factor / 20 km/h; before pickup uses `max(rider_to_restaurant, remaining_prep) + restaurant_to_customer`; after pickup uses `rider_to_customer`; returns `null` when rider location is unknown or order is cancelled.
- `src/main/java/com/tomatolive/tracking/RedisPubSubConfig.java` — Configures `RedisMessageListenerContainer` for Redis Pub/Sub subscriptions.
- `src/main/java/com/tomatolive/tracking/TrackingService.java` — Enforces customer/admin ownership, sends initial `snapshot` SSE event, subscribes to `order:events:<orderId>`, forwards `status`/`location`/`eta` events, sends 15-second heartbeats, and cleans up listeners on disconnect.
- `src/main/java/com/tomatolive/tracking/TrackingController.java` — Exposes `GET /api/orders/:id/track` (`text/event-stream`), authenticated by `Authorization` header or `?token=` (never logged).
- `src/main/java/com/tomatolive/orders/OrderService.java` & `RiderLocationService.java` — Publish `status`, `location`, and `eta` events to `order:events:<orderId>` via Redis Pub/Sub without extra Postgres queries on location pings.
- `src/test/java/com/tomatolive/tracking/TrackingIntegrationTest.java` — Tests ETA math (before pickup, after pickup, `null` when unknown/cancelled) and SSE `?token=` auth + `snapshot` event.

### How one request flows through it
1. Customer opens `GET /api/orders/:id/track?token=<jwt>`.
2. `JwtAuthFilter` authenticates the token (without logging it) and `TrackingService.subscribe` verifies the caller owns the order (or is `admin`).
3. `TrackingService` builds and sends the `snapshot` event (current status, rider location from Redis `riders:geo`, and computed ETA) and subscribes to `order:events:<orderId>`.
4. Whenever the rider pings `POST /api/riders/:id/location` or the order status changes, Redis Pub/Sub pushes `location`, `eta`, and `status` events down the `SseEmitter`, with a 15-second heartbeat keeping the connection alive.

### Why this design, and one alternative rejected
- **Why:** Redis Pub/Sub decouples the producer (rider pings / status changes) from the SSE stream, and reading `order:meta:<orderId>` from Redis lets location pings compute and broadcast `eta` without querying Postgres.
- **Alternative rejected:** Polling Postgres every 2 seconds from the SSE endpoint, which would burn database connections and wake Neon Postgres continuously.

### Verification commands & expected output
```bash
JAVA_HOME=/home/arijit/.jdks/openjdk-27.0.1.1 ./mvnw clean test
```
Expected: `Tests run: 12, Failures: 0, Errors: 0, Skipped: 0` and `BUILD SUCCESS`.

### 3 Interview Questions
1. **Why does SSE pass the JWT via `?token=` as well as `Authorization`?**
   Browser `EventSource` does not support custom headers like `Authorization`, so `?token=` is required for browser clients (and must never be logged).
2. **Why return `null` for ETA instead of an estimate when no rider is assigned?**
   Inventing an ETA before a rider is assigned misleads the customer; returning `null` lets the client show "Finding a rider" honestly.
3. **Why send a 15-second heartbeat on SSE?**
   Proxies and load balancers (like Render's) close idle HTTP connections after 30-60 seconds; periodic comments keep the stream open.

---

## Phase 6: AI support and delay reasons

### What was built (file by file)
- `src/main/java/com/tomatolive/support/DelayReason.java` — Enum for the 10 deterministic delay reasons (`PAYMENT_PENDING`, `RESTAURANT_SLOW_ACCEPT`, `KITCHEN_DELAY`, `NO_RIDER_AVAILABLE`, `OFFER_TIMEOUTS`, `RIDER_SLOW_PICKUP`, `RIDER_OFFLINE`, `TRANSIT_DELAY`, `CANCELLED`, `ON_TIME`).
- `src/main/java/com/tomatolive/support/DelayReasonService.java` — Evaluates an order's current status, timestamps, Redis `riders:lastseen`, and expired offer count to return a deterministic `DelayReason`.
- `src/main/java/com/tomatolive/support/SupportTools.java` — Read-only tools (`get_order`, `get_order_timeline`, `get_rider_eta`, `get_delay_reason`) that enforce order ownership inside every tool.
- `src/main/java/com/tomatolive/support/GeminiClient.java` — Calls the Gemini REST API (`GEMINI_MODEL`, `GEMINI_API_KEY`) via `RestClient` with function calling (up to 3 turns), rejects responses that call no tool or contradict the database status, and returns `null` on timeout/error/quota so the caller falls back.
- `src/main/java/com/tomatolive/support/SupportService.java` & `SupportController.java` — Exposes `POST /api/support/ask` (defaulting to caller's latest order), returning `status`, `eta_minutes`, `delay_reason` from code and `source: "llm" | "fallback"`.
- `src/main/java/com/tomatolive/dispatch/AdminController.java` — Added `GET /api/admin/delays` summarizing active orders by `DelayReason`.
- `src/test/java/com/tomatolive/support/SupportIntegrationTest.java` — Tests latest-order defaulting, ownership (`403`), deterministic fallback, `GET /api/admin/delays`, and status contradiction detection.

### How one request flows through it
1. Customer calls `POST /api/support/ask` with `{"question":"Where is my order?"}` (and optional `order_id`).
2. `SupportService` resolves the order (or latest order for the caller) and enforces ownership via `OrderService.getOrder`.
3. Code computes `eta_minutes` (`TrackingService`) and `delay_reason` (`DelayReasonService`).
4. `GeminiClient` calls Gemini with the 4 read-only tool declarations. If Gemini calls tools and gives a consistent answer, `source` is `"llm"`; if Gemini fails, times out, skips tools, or contradicts `order.status`, `SupportService` builds a deterministic template answer with `source: "fallback"`.

### Why this design, and one alternative rejected
- **Why:** Computing `status`, `eta_minutes`, and `delay_reason` in deterministic Java code—and validating the LLM's output against the DB status—prevents AI hallucinations from misleading customers while still giving natural-language answers when Gemini is healthy.
- **Alternative rejected:** Using a heavy AI framework (like LangChain4j / Spring AI) or letting the LLM return structured `status`/`eta_minutes` JSON directly, which adds memory overhead and risks hallucinated numbers.

### Verification commands & expected output
```bash
JAVA_HOME=/home/arijit/.jdks/temurin-25 ./mvnw clean test
```
Expected: `Tests run: 14, Failures: 0, Errors: 0, Skipped: 0` and `BUILD SUCCESS`.

### 3 Interview Questions
1. **Why must `status`, `eta_minutes`, and `delay_reason` come from code instead of the LLM?**
   LLMs can hallucinate numbers or misstate statuses; computing them in code guarantees the structured fields are always 100% consistent with Postgres and Redis.
2. **How do you prevent a customer from asking the AI about someone else's order?**
   Ownership is enforced both in `SupportService` and inside every `SupportTools` method via `orderService.getOrder(caller, orderId)`.
3. **What happens if Gemini hits quota (429), times out, or skips calling tools?**
   `GeminiClient` returns `null`, and `SupportService` immediately returns a clear template answer built from the real DB/Redis data with `source: "fallback"`.

---

## Phase 7: Simulator, bonus rate limiting, and final README

### What was built (file by file)
- `src/main/java/com/tomatolive/sim/SimulatorMain.java` — Standalone Java load simulator taking `--url`, `--orders`, `--riders`, using `/api/eval/actors`, sending 5s rider GPS pings, signing webhooks, accepting offers, delivering orders, and printing `/api/admin/invariants`.
- `src/main/java/com/tomatolive/shared/RateLimitFilter.java` — Redis-backed fixed-window rate limiter on `/api/auth/**` and `/api/support/ask` (Bonus 1), keeping location, offers, orders, and eval routes unrestricted for load testing.
- `README.md` — Final project documentation with Mermaid architecture diagram, local setup, Render deployment, environment variables, SSE channel docs, design decisions, and known limits.

### How one request flows through it
1. `RateLimitFilter` checks `/api/auth/**` (per IP) and `/api/support/ask` (per user) against a 1-minute Redis counter (`INCR` + `EXPIRE`), returning `429 RATE_LIMITED` if exceeded.
2. `SimulatorMain` drives the full end-to-end lifecycle concurrently over HTTP against either `http://localhost:8080` or your live Render URL and finishes by verifying `double_assignments == 0` and `over_capacity_riders == 0`.

### Why this design, and one alternative rejected
- **Why:** Putting `SimulatorMain` in `src/main/java` lets it run with one standard Maven command (`./mvnw -q exec:java -Dexec.mainClass=com.tomatolive.sim.SimulatorMain ...`) using the exact `HttpClient` and Jackson 3 dependencies already in `pom.xml`.
- **Alternative rejected:** Writing a separate Python/Node script, which would duplicate HMAC signing and JSON models outside the Java codebase.

### Verification commands & expected output
```bash
JAVA_HOME=/home/arijit/.jdks/temurin-25 ./mvnw clean test
```
Expected: `Tests run: 14, Failures: 0, Errors: 0, Skipped: 0` and `BUILD SUCCESS`.

### 3 Interview Questions
1. **Why rate-limit `/api/auth/**` and `/api/support/ask` but not `/api/riders/:id/location`?**
   Auth (brute-force) and AI support (Gemini API cost) are abuse-prone, whereas 100 riders pinging every 5 seconds is normal high-frequency traffic.
2. **What does `/api/admin/invariants` prove after a 200-order simulation?**
   It proves that under concurrent load, no order was accepted by two riders (`double_assignments == 0`) and no rider exceeded their capacity (`over_capacity_riders == 0`).
3. **Why does the simulator use `/api/eval/actors` instead of `/api/auth/register`?**
   Bulk-inserting 300+ actors without BCrypt hashing lets the load test start in milliseconds instead of ~30 seconds.
