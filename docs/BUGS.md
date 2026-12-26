
## Phase 5
1. **Error:** `NoClassDefFoundError: TrackingService` when loading `TrackingController`.
   - **Cause:** `RedisPubSubConfig` (`@Configuration`) was declared as a static nested class inside `TrackingService` (`@Service`), causing Spring's configuration class enhancement to fail resolving it.
   - **Fix:** Extracted `RedisPubSubConfig` into its own top-level class `src/main/java/com/tomatolive/tracking/RedisPubSubConfig.java`.


## Phase 6
1. **Error:** `ClassNotFoundException: AuthPrincipal` (unqualified class name in `OrderController` bytecode) when compiling with JDK 27 using `--release 25`.
   - **Cause:** JDK 27 `javac` with `--release 25` emitted unqualified class descriptors in method signatures.
   - **Fix:** Installed Temurin JDK 25 (`25.0.5.1`) in `~/.jdks/temurin-25` and ran `./mvnw clean test` with `JAVA_HOME=/home/arijit/.jdks/temurin-25`.
