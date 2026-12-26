# Bugs & Fixes Log

## Phase 0
1. **Error:** `Fatal error compiling: error: release version 25 not supported` when running `./mvnw test` with the default system `java` (`openjdk 21.0.13.1`).
   - **Cause:** `pom.xml` targets Java 25 (`<java.version>25</java.version>`), which `javac` from JDK 21 cannot compile.
   - **Fix:** Ran Maven with `JAVA_HOME=/home/arijit/.jdks/openjdk-27.0.1.1` (JDK 27 supports `--release 25`).
