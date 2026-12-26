# AI Usage Log

## Phase 0: What AI generated
- Generated `pom.xml`, `mvnw` setup, `Dockerfile`, `docker-compose.yml`, `.gitignore`, `.env.example`.
- Generated Spring Boot Phase 0 application (`TomatoLiveApplication`, `HealthController`, `OpenApiConfig`, `ApiException`, `ErrorResponse`, `GlobalExceptionHandler`, `application.yml`) and `HealthControllerTest`.
- Generated initial `docs/WALKTHROUGH.md`, `docs/BUGS.md`, and `docs/AI_USAGE.md`.

## What I checked and changed
*(To be filled in by the project owner.)*


## Phase 1: What AI generated
- Updated `pom.xml` with JDBC, Flyway, PostgreSQL, Spring Security, and JJWT dependencies.
- Generated `src/main/resources/db/migration/V1__init.sql`.
- Generated `auth` package (`Role`, `AuthPrincipal`, `JwtService`, `JwtAuthFilter`, `SecurityConfig`, `AuthService`, `AuthController`, `AdminSeeder`).
- Generated `eval` package (`EvalService`, `EvalController`) and `AuthAndEvalIntegrationTest`.
- Appended Phase 1 notes to `docs/WALKTHROUGH.md`, `docs/BUGS.md`, and `docs/AI_USAGE.md`.

## Phase 2: What AI generated
- Generated `orders` package (`OrderStatus`, `PaymentStatus`, `OrderResponse`, `OrderService`, `OrderController`).
- Generated `payments` package (`PaymentWebhookService`, `PaymentWebhookController`).
- Generated `OrderAndPaymentIntegrationTest`.
- Appended Phase 2 notes to `docs/WALKTHROUGH.md` and `docs/AI_USAGE.md`.

## Phase 3: What AI generated
- Added `spring-boot-starter-data-redis` to `pom.xml`, `@EnableScheduling` + `Clock` bean to `TomatoLiveApplication.java`.
- Generated `riders` package (`RiderLocationService`, `RiderController`, `RiderOfflineSweeper`) and `RiderLocationIntegrationTest`.
- Appended Phase 3 notes to `docs/WALKTHROUGH.md` and `docs/AI_USAGE.md`.

## Phase 4: What AI generated
- Generated `dispatch` package (`DispatchQueue`, `DispatchService`, `DispatchWorker`, `OfferController`, `AdminController`).
- Updated `OrderService.java` with after-commit dispatch and cleanup hooks.
- Generated `DispatchIntegrationTest`.
- Appended Phase 4 notes to `docs/WALKTHROUGH.md`, `docs/BUGS.md`, and `docs/AI_USAGE.md`.

## Phase 5: What AI generated
- Generated `tracking` package (`EtaCalculator`, `RedisPubSubConfig`, `TrackingService`, `TrackingController`).
- Updated `OrderService.java`, `DispatchService.java`, and `RiderLocationService.java` to publish `status` and `eta` events via Redis Pub/Sub.
- Generated `TrackingIntegrationTest`.
- Appended Phase 5 notes to `docs/WALKTHROUGH.md`, `docs/BUGS.md`, and `docs/AI_USAGE.md`.

## Phase 6: What AI generated
- Generated `support` package (`DelayReason`, `DelayReasonService`, `SupportTools`, `GeminiClient`, `SupportService`, `SupportController`).
- Updated `AdminController.java` with `GET /api/admin/delays` and `OrderService.java` (`if`-based role checks).
- Generated `SupportIntegrationTest`.
- Appended Phase 6 notes to `docs/WALKTHROUGH.md`, `docs/BUGS.md`, and `docs/AI_USAGE.md`.

## Phase 7: What AI generated
- Generated `SimulatorMain.java`, `RateLimitFilter.java`, and `README.md`.
- Appended Phase 7 notes to `docs/WALKTHROUGH.md` and `docs/AI_USAGE.md`.
