# Bugs & Fixes Log

## Phase 0
1. **Error:** `Fatal error compiling: error: release version 25 not supported` when running `./mvnw test` with the default system `java` (`openjdk 21.0.13.1`).
   - **Cause:** `pom.xml` targets Java 25 (`<java.version>25</java.version>`), which `javac` from JDK 21 cannot compile.
   - **Fix:** Ran Maven with `JAVA_HOME=/home/arijit/.jdks/openjdk-27.0.1.1` (JDK 27 supports `--release 25`).


## Phase 1
1. **Error:** `No qualifying bean of type 'com.fasterxml.jackson.databind.ObjectMapper' available` when starting the Spring context.
   - **Cause:** Spring Boot 4.x migrated to Jackson 3 (`tools.jackson.databind.ObjectMapper`), whereas `SecurityConfig` and `AuthAndEvalIntegrationTest` imported Jackson 2's `com.fasterxml.jackson.databind.ObjectMapper`.
   - **Fix:** Switched imports to `tools.jackson.databind.ObjectMapper`.
2. **Error:** `HealthControllerTest.unknownRouteReturnsStandard404Error` returned `401` instead of `404`.
   - **Cause:** Once Spring Security was added, unauthenticated requests to unknown routes were rejected with `401 UNAUTHORIZED` before reaching `DispatcherServlet`.
   - **Fix:** Issued a valid JWT in `HealthControllerTest.unknownRouteReturnsStandard404Error` so the request passes authentication and exercises the `404 NOT_FOUND` handler.
