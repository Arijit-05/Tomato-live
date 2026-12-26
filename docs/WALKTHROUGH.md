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
