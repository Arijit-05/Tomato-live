
## Phase 5
1. **Error:** `NoClassDefFoundError: TrackingService` when loading `TrackingController`.
   - **Cause:** `RedisPubSubConfig` (`@Configuration`) was declared as a static nested class inside `TrackingService` (`@Service`), causing Spring's configuration class enhancement to fail resolving it.
   - **Fix:** Extracted `RedisPubSubConfig` into its own top-level class `src/main/java/com/tomatolive/tracking/RedisPubSubConfig.java`.
