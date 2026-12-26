# Tomato Live: build specification

You are building this with me. I must explain every part of it in a recorded technical walkthrough, so teaching me matters as much as working code.

## How you must work
1. Build ONE phase at a time (see "Phases"). After each phase, STOP and wait until I type "next".
2. At the end of each phase, explain in simple English:
   - what you built, file by file
   - how one request flows through it
   - why this design, and one alternative you rejected
   - the exact commands I run to verify it, and the expected output
   - 3 questions an interviewer may ask, with short answers
3. Append that explanation to `docs/WALKTHROUGH.md`.
4. Run the code and tests yourself before you say a phase works. If something fails, record the error, cause and fix in `docs/BUGS.md`. Never fake, skip or weaken a test.
5. After each phase, commit with a clear message and push. Never rewrite or backdate git history.
6. Keep code small and readable. No extra features, no ORM, no frontend.
7. Never commit secrets. Keep `.env` in `.gitignore` and provide `.env.example`.
8. Keep `docs/AI_USAGE.md`: what AI generated, and an empty "What I checked and changed" section for me to fill in myself.

## Stack (mandatory: Spring Boot, Java only, no TypeScript or Node)
- Java 25, Spring Boot 4.1.x (latest patch), Maven with the wrapper (`mvnw`)
- Spring Web MVC, Bean Validation, Spring Security with JWT
- Spring Data JDBC / `JdbcClient` with plain SQL, Flyway migrations, PostgreSQL. No JPA/Hibernate, so every lock and query is visible.
- Spring Data Redis (`StringRedisTemplate`) for GEO, the job queue and pub/sub
- Job queue without a library: a Redis sorted set `dispatch:jobs` scored by run-at time. A `@Scheduled` worker polls every 500 ms, claims due jobs atomically with a small Lua script, and runs them on a bounded thread pool. The recovery rules below cover a crash after claiming.
- `SseEmitter` for tracking
- springdoc-openapi 3.x, with Swagger UI at `/docs`
- Call the Gemini REST API with `RestClient` (no AI framework)
- JUnit 5 and Testcontainers; Docker Compose for local Postgres and Redis
- Check that every dependency supports this Spring Boot version before adding it.

One deployable application (API, worker and SSE), split into packages: `auth`, `orders`, `payments`, `riders`, `dispatch`, `tracking`, `support`, `eval`, `shared`.

Postgres is the source of truth. Redis holds live locations, the queue and pub/sub, and must be safe to lose.

## Required API (keep paths and shapes exactly)
- `POST /api/orders` with header `Idempotency-Key`
- `POST /api/orders/:id/status` body `{"status": "..."}`
- `POST /api/riders/:id/location` body `{"lat", "lng"}`
- `GET /api/riders/:id/offers` returns `{"offers":[{"offer_id","order_id"}]}`
- `POST /api/riders/:id/offers/:offerId/accept`
- `GET /api/orders/:id`
- `GET /api/orders/:id/track` (SSE)
- `POST /api/payments/webhook`
- `POST /api/support/ask`
- `POST /api/eval/actors`
- `GET /health` (must NOT touch Postgres)

Also: `POST /api/auth/register`, `POST /api/auth/login`, `GET /api/admin/delays`, `GET /api/admin/invariants`.

## Auth, validation, errors
- JWT with roles customer, restaurant, rider, admin. Admin is seeded from env and cannot self-register.
- Every route checks role AND ownership (a rider acts only as itself; a customer sees only own orders).
- Validate every input with JSON schemas, which also generate the OpenAPI docs.
- One error format everywhere, including 404 and unexpected errors: `{"error":{"code":"OFFER_EXPIRED","message":"...","details":{}}}`

## Eval hook (only when `ENABLE_EVAL_HOOKS=true`)
`POST /api/eval/actors` body `{"riders":n,"restaurants":n,"customers":n,"near":{"lat","lng"},"rider_capacity":2}` returns `{"riders":[{"id","token","capacity"}],"restaurants":[{"id","token"}],"customers":[{"id","token"}]}`.
Use bulk inserts and no password hashing. Give restaurants and customers random coordinates within 2 km of `near`. Token lifetime 60 days. Riders come online only when they send a location.

## Orders
- The brief does not fix the create body. Accept `restaurant_id`, optional `items:[{name, qty, price}]`, optional `total`, optional delivery `{lat,lng}` (default: customer's stored location). Compute total from items when present.
- Order JSON always includes `id`, `status`, `total`, plus `payment_status`, `rider_id` and timestamps.
- Idempotency: unique `(customer_id, key)` with a hash of the request body, written in the same transaction as the order. Same key and body returns the original order, even for concurrent requests. Same key with a different body returns 422. Missing header returns 400.

## State machine
`PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED`, plus `CANCELLED`.
- restaurant: ACCEPTED (only if payment_status = PAID), READY
- assigned rider: PICKED_UP, DELIVERED
- cancel: customer from PLACED; restaurant from PLACED or ACCEPTED; admin from PLACED, ACCEPTED or READY
- Anything else returns 409 `ILLEGAL_TRANSITION`.
- Each change locks the order row (`SELECT ... FOR UPDATE`), checks the current status, and writes an `order_events` row in the same transaction.
- DELIVERED and CANCELLED release the rider's capacity and cancel pending offers in the same transaction.

## Payment webhook
- Header `X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>`. Use the RAW bytes of the body and `MessageDigest.isEqual`.
- Secret from env `WEBHOOK_SECRET` (deployment value `whsec_aiopen_r2_test`), used as a plain string.
- Reject missing, malformed or wrong signatures (401) and timestamps more than 300 seconds from now (400).
- Body `{"id","type":"payment.succeeded","data":{"order_id","amount"}}`. Amount must equal the order total.
- Event id is a primary key, inserted in the same transaction as the payment update. A repeated event returns 200 `{"duplicate":true}` and changes nothing.

## Rider locations
- A ping writes ONLY to Redis, in one pipeline: `GEOADD riders:geo`, `ZADD riders:lastseen`.
- Redis keeps each rider's active order ids and each order's pickup and drop points, so a ping can publish tracking events without querying Postgres.
- Every 10 seconds remove riders silent for 60 seconds from both sets. Dispatch also filters on lastseen, so correctness never depends on the sweeper.

## Dispatch (the most important part)
Schema safety nets:
- `riders.active_count` with `CHECK (active_count >= 0 AND active_count <= capacity)`
- partial unique index: one PENDING offer per order
- partial unique index: one ACCEPTED offer per order (cancelled orders set it to CANCELLED)

Flow:
- READY adds a job to `dispatch:jobs` only after the transaction commits. Dispatch never runs inside the HTTP request.
- Worker: `GEOSEARCH` nearest online riders within `DISPATCH_RADIUS_KM` (default 5). Skip riders already offered this order.
- For each candidate, in one transaction: lock the order (still READY, no rider, no pending offer); lock the rider with `FOR UPDATE SKIP LOCKED`; require `active_count + unexpired pending offers < capacity`; insert the offer with `expires_at = now + 30s` (env `OFFER_TIMEOUT_MS`).
- Then enqueue a delayed expiry job. It expires the offer only if still PENDING, then dispatches again.
- No candidate: retry after 3 to 10 seconds. When everyone nearby has been tried, start a new round.
- Accept, in one transaction, always locking order, then offer, then rider: offer belongs to this rider, is PENDING and `expires_at > clock_timestamp()`; order is READY with no rider; `UPDATE riders SET active_count = active_count + 1 WHERE id = $1 AND active_count < capacity`; assign the order; mark the offer ACCEPTED.
- Accept after timeout returns 409 `OFFER_EXPIRED`. Repeating a successful accept returns 200. Losing a race returns 409.

Recovery: on boot and on Redis reconnect, rebuild Redis data and re-enqueue READY unassigned orders from Postgres. Keep a Redis set of orders awaiting dispatch; run a 15-second reconciler only while it is non-empty.

IMPORTANT for free hosting: when there are no active orders, the app must make NO Postgres queries, so the database can sleep. Set the Hikari pool `minimum-idle` to 0, and do not use a health check that queries the database.

## Tracking and ETA
- SSE auth by `Authorization` header or `?token=` (never log the token). Only the order's customer or an admin.
- On connect send a `snapshot` event, then `status`, `location` and `eta` events through Redis pub/sub, with a heartbeat every 15 seconds. Clean up on disconnect.
- ETA = haversine distance x 1.3 road factor / 20 km/h. Before pickup: rider to restaurant, remaining prep time, restaurant to customer. After pickup: rider to customer. Return `null` when unknown. Never invent one.

## AI support
- `POST /api/support/ask` body `{"question", "order_id"?}` (default: caller's latest order). Returns `{"answer","order_id","status","eta_minutes","delay_reason","source":"llm"|"fallback"}`.
- `status`, `eta_minutes` and `delay_reason` come from code, never from the model.
- Gemini function calling with read-only tools: `get_order`, `get_order_timeline`, `get_rider_eta`, `get_delay_reason`. Ownership is enforced inside the tools.
- Delay reasons are deterministic rules: PAYMENT_PENDING, RESTAURANT_SLOW_ACCEPT, KITCHEN_DELAY, NO_RIDER_AVAILABLE, OFFER_TIMEOUTS, RIDER_SLOW_PICKUP, RIDER_OFFLINE, TRANSIT_DELAY, CANCELLED, ON_TIME.
- If the model fails, times out, hits quota, calls no tool, or states a status that contradicts the database, return a template answer built from the data (`source:"fallback"`).
- Model name from env `GEMINI_MODEL`; key from `GEMINI_API_KEY`.

## Bonus (only after all mandatory tests pass)
1. Rate limiting per user on auth and support routes. Keep location, offers, order and eval routes generous enough for a load test of 100 riders and 300 orders in 2 minutes.
2. Batching: prefer a rider who already has one un-picked-up order from the same or a nearby restaurant with a nearby drop, within capacity. ETA must include the extra stop.

## Tests and simulator
- Integration tests on real Postgres and Redis: 50 parallel accepts of one offer gives exactly one winner; parallel dispatch of many orders never exceeds capacity; accept after expiry is rejected; illegal transitions; duplicate Idempotency-Key; forged, stale and repeated webhooks; rider offline after 60s (inject the clock or shorten by env).
- A Java simulator (a separate main class, run with one documented Maven command, taking `--url`, `--orders 200`, `--riders 100`): uses the eval hook, sends pings every 5s, signs webhooks, moves riders, accepts offers, delivers orders, and finishes by printing `/api/admin/invariants` (double assignments and over-capacity riders, both must be 0).

## Deployment
Render free web service using the **Docker** runtime (Singapore), Neon free Postgres (Singapore, pooled connection), Render free Key Value with `noeviction`.
- Write a multi-stage `Dockerfile`: build with a JDK 25 image, run on a JRE 25 image.
- The instance has 512 MB RAM and very little CPU: set `JAVA_TOOL_OPTIONS="-XX:+UseSerialGC -XX:MaxRAMPercentage=60 -Xss512k"`, keep dependencies small, and use a small connection pool (10).
- `server.port=${PORT:8080}`, `spring.data.redis.url=${REDIS_URL}`, datasource from `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`. Flyway runs on startup.

README must include: live URL, setup, env vars, architecture diagram (Mermaid), SSE channel docs, design decisions, known limits.

## Phases
0. Scaffold, `/health`, `/docs`, error format, Docker Compose, then guide me to deploy it
1. Database schema, auth and roles, eval hook
2. Orders, idempotency, state machine, payment webhook
3. Rider locations and offline detection
4. Dispatch worker, offers, accept, race tests
5. SSE tracking and ETA
6. AI support and delay reasons
7. Simulator, run it against the live URL, bonus, final README