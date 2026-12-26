# Tomato Live

Real-time food delivery backend built with **Java 25**, **Spring Boot 4.1.4**, **PostgreSQL** (`JdbcClient` + Flyway), **Redis** (GEO, Lua job queue, Pub/Sub), **SSE**, and **Gemini function calling**.

- **Live URL:** `https://tomato-live-ugnl.onrender.com` (Swagger UI at `/docs`, health at `/health`)

---

## Architecture

```mermaid
flowchart LR
    C[Customer / Restaurant / Rider] -->|HTTPS + JWT| API[Spring Boot API]
    API -->|Orders, Offers, Locks| PG[(PostgreSQL / Neon)]
    API -->|GEOADD, ZADD, Lua Queue| R[(Redis)]
    W[Dispatch Worker @Scheduled 500ms] -->|Lua Claim + GEOSEARCH| R
    W -->|FOR UPDATE SKIP LOCKED| PG
    R -->|Pub/Sub order:events:id| SSE[SseEmitter /track]
    SSE -->|snapshot, status, location, eta| C
    API -->|Function Calling| G[Gemini REST API]
```

---

## Local Setup

### Prerequisites
- **Java 25** (e.g. Temurin 25)
- **PostgreSQL 16** and **Redis 7** (via `docker compose up -d` or cloud Neon + Upstash)

### Run Locally
```bash
cp .env.example .env
# Fill in SPRING_DATASOURCE_*, REDIS_URL, JWT_SECRET, WEBHOOK_SECRET, ADMIN_*, GEMINI_API_KEY
./mvnw spring-boot:run
```

Open:
- Health: `http://localhost:8080/health`
- OpenAPI / Swagger UI: `http://localhost:8080/docs`

### Run Tests
```bash
./mvnw clean test
```

### Run Load Simulator
```bash
./mvnw -q exec:java -Dexec.mainClass=com.tomatolive.sim.SimulatorMain \
  -Dexec.args="--url http://localhost:8080 --orders 200 --riders 100"
```
Against your live Render URL:
```bash
ADMIN_EMAIL=admin@example.com ADMIN_PASSWORD=secret \
./mvnw -q exec:java -Dexec.mainClass=com.tomatolive.sim.SimulatorMain \
  -Dexec.args="--url https://your-service.onrender.com --orders 200 --riders 100"
```
The simulator creates actors via `/api/eval/actors`, pings rider locations every 5s, signs payment webhooks, accepts offers, delivers orders, and prints `/api/admin/invariants` (`double_assignments: 0`, `over_capacity_riders: 0`).

---

## Environment Variables

| Variable | Description | Default |
|---|---|---|
| `PORT` | HTTP server port | `8080` |
| `SPRING_DATASOURCE_URL` | PostgreSQL JDBC URL | — |
| `SPRING_DATASOURCE_USERNAME` | PostgreSQL user | — |
| `SPRING_DATASOURCE_PASSWORD` | PostgreSQL password | — |
| `REDIS_URL` | Redis connection URL (`redis://` or `rediss://`) | — |
| `JWT_SECRET` | HMAC-SHA256 secret for JWTs | dev fallback |
| `WEBHOOK_SECRET` | Payment webhook HMAC secret | `whsec_aiopen_r2_test` |
| `ADMIN_EMAIL` | Seeded admin email | — |
| `ADMIN_PASSWORD` | Seeded admin password | — |
| `ENABLE_EVAL_HOOKS` | Enable `/api/eval/actors` | `true` |
| `OFFER_TIMEOUT_MS` | Dispatch offer expiry (ms) | `30000` |
| `DISPATCH_RADIUS_KM` | Rider search radius (km) | `5` |
| `RIDER_OFFLINE_TIMEOUT_MS` | Rider silent offline threshold (ms) | `60000` |
| `GEMINI_API_KEY` | Google Gemini API key | — |
| `GEMINI_MODEL` | Gemini model name | `gemini-3.1-flash-lite` |

---

## SSE Channel Docs (`GET /api/orders/:id/track`)

- **Auth:** `Authorization: Bearer <token>` header or `?token=<token>` query param (only the order's customer or an `admin`).
- **Redis Pub/Sub channel:** `order:events:<orderId>`
- **Events:**
  - `snapshot`: sent immediately on connect (`order_id`, `status`, `payment_status`, `rider_id`, `location`, `eta_minutes`)
  - `status`: emitted after commit on every order state transition
  - `location`: emitted on each rider GPS ping (via Redis `rider:active_orders:<riderId>`, zero Postgres queries)
  - `eta`: emitted alongside `location` using haversine × 1.3 road factor / 20 km/h (`null` when unknown)
  - Heartbeat comment every 15 seconds.

---

## Design Decisions
1. **Plain SQL (`JdbcClient` + Flyway) over JPA:** Keeps `SELECT ... FOR UPDATE SKIP LOCKED`, partial unique indexes, and transaction boundaries explicit with minimal memory overhead.
2. **Redis sorted-set job queue + Lua claiming:** Atomic `ZRANGEBYSCORE` + `ZREM` avoids external queue brokers while supporting delayed retries and 30s offer expiries.
3. **Database-sleep friendly:** `GET /health` never touches Postgres, Hikari `minimum-idle: 0`, rider pings write only to Redis, and the 15s reconciler skips Postgres when `dispatch:awaiting` is empty.
4. **Deterministic AI guardrails:** `status`, `eta_minutes`, and `delay_reason` are computed in code; Gemini function calling is validated against the DB status with automatic template fallback.

## Known Limits
- Single-instance in-memory `SseEmitter` registry (horizontal scaling would keep working via Redis Pub/Sub, though each client stays pinned to its connected instance).
- Fixed default kitchen prep time (10 minutes from `ACCEPTED`) rather than per-restaurant dynamic prep times.
- Rate limiting uses a simple Redis 1-minute fixed window on `/api/auth/**` and `/api/support/ask`.

