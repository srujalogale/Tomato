# Tomato Dispatch Backend

Single-deployable Spring Boot backend for city-scale food delivery dispatch (`50,000` orders/day). Manages auth and roles, idempotent order creation, state-machine enforcement, signed payment webhooks, Redis GEO rider tracking, atomic dispatch under load, SSE live tracking with ETA, and grounded AI support.

## Live Deployment
- **Base URL:** https://tomato-api-production-25732b69.up.railway.app
- **OpenAPI / Swagger UI:** https://tomato-api-production-25732b69.up.railway.app/docs
- **Simple Web UI:**
  - Customer: https://tomato-api-production-25732b69.up.railway.app/customer.html
  - Restaurant: https://tomato-api-production-25732b69.up.railway.app/restaurant.html
  - Rider: https://tomato-api-production-25732b69.up.railway.app/rider.html
- **Hosting:** Railway trial plan (`tomato-api` Java 21 Dockerfile + MySQL 8.4 + Redis 8.2) with `EVAL_ENABLED=true` and low-memory JVM flags (`-Xms64m -Xmx256m -XX:MaxMetaspaceSize=128m -XX:+UseSerialGC`).

## Tech Stack
- Java 21 bytecode target (Spring Boot `4.0.10`, compiles for release 21, runs on JDK 21 and JDK 25)
- Maven Wrapper (`./mvnw`)
- MySQL 8.4 + Flyway migrations (`V1`–`V4`)
- Redis 7 (`GEO` + `last_seen` sorted set for live rider locations)
- Spring Security + HS256 JWT (`>= 24h` expiry)
- Server-Sent Events (SSE) for live tracking
- springdoc OpenAPI / Swagger UI at `/docs`
- Optional Gemini API phrasing for `/api/support/ask` with deterministic rule-based fallback
- Plain HTML/CSS/JS frontend in `src/main/resources/static/`

## Setup
1. Copy the environment template and fill in your values (never commit `.env`):
   ```bash
   cp .env.example .env
   ```
   Required / key env variables:
   - `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER`, `DB_PASSWORD`, `MYSQL_ROOT_PASSWORD`
   - `REDIS_HOST`, `REDIS_PORT`, `REDIS_PASSWORD` (optional)
   - `JWT_SECRET` (at least 32 bytes for HS256), `JWT_EXPIRATION_SECONDS` (`>= 86400`), `JWT_ISSUER`
   - `ADMIN_NAME`, `ADMIN_EMAIL`, `ADMIN_PASSWORD` (seeds the `ADMIN` account on startup if absent)
   - `EVAL_ENABLED` (`true` enables `POST /api/eval/actors`; keep `false` in strict production)
   - `WEBHOOK_SECRET` (HMAC-SHA256 signing secret), `WEBHOOK_MAX_AGE_SECONDS` (default `300`)
   - `GEMINI_API_KEY` (optional), `GEMINI_MODEL` (default `gemini-3.5-flash-lite`)

   > **Note (macOS / local port conflict):** If port `3306` is already in use locally, set `DB_PORT=3307` in `.env`. Docker Compose maps `${DB_PORT:-3306}:3306`.

2. Start MySQL and Redis with Docker Compose:
   ```bash
   docker compose up -d
   ```

3. Load `.env` into your shell and run the app:
   ```bash
   set -a && source .env && set +a
   ./mvnw spring-boot:run
   ```

4. Open Swagger UI at `http://localhost:8080/docs`.

## Run Tests
With MySQL and Redis running (integration tests use a separate `tomato_test` database created automatically):
```bash
set -a && source .env && set +a
./mvnw test
```
By default, tests connect as `root` using `MYSQL_ROOT_PASSWORD` from `.env` (override with `TEST_DB_USER` / `TEST_DB_PASSWORD` if needed).

## Load Simulator
Run the 100-rider, 300-order simulator in [simulator/load_test.py](simulator/load_test.py) against a running server:
```bash
WEBHOOK_SECRET=your_webhook_secret python3 -u simulator/load_test.py
```
The simulator creates 100 riders (`capacity=2`), 10 restaurants, and 300 customers via `POST /api/eval/actors`, moves riders every 5 seconds, submits 300 orders over 2 minutes with signed payment webhooks, drives every order to `DELIVERED`, and checks for double assignments, capacity violations, error counts, and `p50`/`p95` dispatch latency (`READY -> offer`).

## Error Format
Every error response (including `400`, `401`, `403`, `404`, `409`, `410`, `429`, `500`) uses one JSON shape:
```json
{
  "error": {
    "code": "RATE_LIMITED",
    "message": "Too many requests. Please try again later.",
    "details": []
  }
}
```

## Rate Limits
In-memory sliding-window limiter (single app instance):
- `POST /api/auth/login`: **10 requests / minute per IP**
- `POST /api/support/ask`: **10 requests / minute per IP**
- `POST /api/orders`: **600 requests / minute per authenticated customer account** (`userId` from JWT)
- `POST /api/riders/{id}/location` and `POST /api/payments/webhook`: **not rate limited**

Exceeded requests return `429 Too Many Requests` with `Retry-After: 60` and `error.code = "RATE_LIMITED"`.

## API Reference
Authenticated endpoints require `Authorization: Bearer <jwt>`. `GET /api/orders/{id}/track` also accepts `?token=<jwt>` for browser `EventSource`.

### Auth

#### `POST /api/auth/register` (public)
Creates a `CUSTOMER`, `RESTAURANT`, or `RIDER` (`ADMIN` is rejected). `capacity` (1–20) applies to riders.
```json
// Request
{
  "name": "Alice",
  "email": "alice@example.com",
  "password": "password123",
  "role": "CUSTOMER",
  "capacity": null
}
// Response 201 Created
{
  "token": "<jwt>",
  "token_type": "Bearer",
  "expires_in": 86400,
  "user": {
    "id": 1,
    "name": "Alice",
    "email": "alice@example.com",
    "role": "CUSTOMER",
    "capacity": null,
    "lat": null,
    "lng": null,
    "createdAt": "2026-12-24T12:00:00Z"
  }
}
```

#### `POST /api/auth/login` (public, rate-limited 10/min per IP)
```json
// Request
{
  "email": "alice@example.com",
  "password": "password123"
}
// Response 200 OK
{
  "token": "<jwt>",
  "token_type": "Bearer",
  "expires_in": 86400,
  "user": {
    "id": 1,
    "name": "Alice",
    "email": "alice@example.com",
    "role": "CUSTOMER",
    "capacity": null,
    "lat": null,
    "lng": null,
    "createdAt": "2026-12-24T12:00:00Z"
  }
}
```

#### `GET /api/auth/me` (any authenticated role)
```json
// Response 200 OK
{
  "id": 1,
  "name": "Alice",
  "email": "alice@example.com",
  "role": "CUSTOMER",
  "capacity": null,
  "lat": null,
  "lng": null,
  "createdAt": "2026-12-24T12:00:00Z"
}
```

### Admin

#### `GET /api/admin/ping` (`ADMIN` only)
```json
// Response 200 OK
{
  "status": "ok",
  "user_id": 1,
  "role": "ADMIN"
}
```

### Eval Test Hook

#### `POST /api/eval/actors` (public when `EVAL_ENABLED=true`, else `404`)
Creates riders, restaurants, and customers near `(lat, lng)` and returns working JWTs. Eval actors store a non-matching password hash (fast bulk creation; cannot log in with a password). Rider starting positions are also seeded in Redis.
```json
// Request
{
  "riders": 2,
  "restaurants": 1,
  "customers": 1,
  "near": { "lat": 12.97, "lng": 77.59 },
  "rider_capacity": 2
}
// Response 200 OK
{
  "riders": [
    { "id": 10, "token": "<jwt>", "capacity": 2 },
    { "id": 11, "token": "<jwt>", "capacity": 2 }
  ],
  "restaurants": [
    { "id": 12, "token": "<jwt>" }
  ],
  "customers": [
    { "id": 13, "token": "<jwt>" }
  ]
}
```

### Orders

#### `POST /api/orders` (`CUSTOMER` only, rate-limited 600/min per customer)
Requires header `Idempotency-Key: <unique-string>` (max 128 chars). Replays with the same `(customer_id, idempotency_key)` return the existing order (`200 OK`) instead of creating a duplicate (enforced by a unique DB constraint). `delivery_lat` and `delivery_lng` are optional; if omitted, the customer's saved coordinates are used.
```json
// Request (Header: Idempotency-Key: order-key-001)
{
  "restaurant_id": 12,
  "items": [
    { "name": "Dosa", "quantity": 2, "price": 120.00 }
  ],
  "delivery_lat": 12.98,
  "delivery_lng": 77.60
}
// Response 201 Created (or 200 OK on idempotent replay)
{
  "id": 101,
  "status": "PLACED",
  "total": 240.00,
  "payment_status": "PENDING",
  "customer_id": 13,
  "restaurant_id": 12,
  "rider_id": null,
  "rider_location": null,
  "eta_seconds": null,
  "idempotency_key": "order-key-001",
  "items": [
    { "name": "Dosa", "quantity": 2, "price": 120.00 }
  ],
  "delivery_lat": 12.98,
  "delivery_lng": 77.60,
  "paid_at": null,
  "created_at": "2026-12-24T12:01:00Z",
  "updated_at": "2026-12-24T12:01:00Z"
}
```

#### `GET /api/orders/{id}` (order's customer, restaurant, assigned rider, or `ADMIN`)
Returns the same `OrderResponse` shape as above, including live `rider_location` (`{"lat": ..., "lng": ...}` or `null`) and `eta_seconds` (or `null`) for polling.

#### `POST /api/orders/{id}/status` (role-gated state transitions)
Allowed moves:
- `PLACED -> ACCEPTED` (`RESTAURANT` or `ADMIN`; requires `payment_status = PAID`)
- `ACCEPTED -> READY` (`RESTAURANT` or `ADMIN`; enqueues a dispatch job)
- `READY -> PICKED_UP` (assigned `RIDER` or `ADMIN`)
- `PICKED_UP -> DELIVERED` (assigned `RIDER` or `ADMIN`)
- `PLACED | ACCEPTED -> CANCELLED` (order's `CUSTOMER`, `RESTAURANT`, or `ADMIN`)

Illegal transitions return `409 ILLEGAL_TRANSITION`. Accepting before payment returns `409 PAYMENT_REQUIRED`.
```json
// Request
{
  "status": "ACCEPTED"
}
// Response 200 OK (same OrderResponse shape as GET /api/orders/{id})
{
  "id": 101,
  "status": "ACCEPTED",
  "total": 240.00,
  "payment_status": "PAID",
  "customer_id": 13,
  "restaurant_id": 12,
  "rider_id": null,
  "rider_location": null,
  "eta_seconds": null,
  "idempotency_key": "order-key-001",
  "items": [
    { "name": "Dosa", "quantity": 2, "price": 120.00 }
  ],
  "delivery_lat": 12.98,
  "delivery_lng": 77.60,
  "paid_at": "2026-12-24T12:01:05Z",
  "created_at": "2026-12-24T12:01:00Z",
  "updated_at": "2026-12-24T12:01:06Z"
}
```

#### `GET /api/orders/{id}/track` (SSE; order's customer, restaurant, assigned rider, or `ADMIN`)
Accepts `Authorization: Bearer <jwt>` or `?token=<jwt>`. Responds with `Content-Type: text/event-stream`.
```text
event: snapshot
data: {"order_id":101,"status":"READY","rider_id":10,"rider_location":{"lat":12.97,"lng":77.59},"eta_seconds":180}

event: rider_location
data: {"order_id":101,"rider_id":10,"lat":12.972,"lng":77.593}

event: eta
data: {"order_id":101,"eta_seconds":140}

event: status
data: {"order_id":101,"status":"PICKED_UP","rider_id":10,"rider_location":{"lat":12.972,"lng":77.593},"eta_seconds":155}

: heartbeat
```

### Payments

#### `POST /api/payments/webhook` (public, HMAC-SHA256 verified, not rate limited)
Header required:
`X-Signature: t=<unix_seconds>,v1=<hex HMAC-SHA256(WEBHOOK_SECRET, "<t>.<raw_body>")>`

Verifies the exact raw request bytes before parsing JSON. Rejects missing/bad signatures (`401`), timestamps older than 5 minutes (`401`), and amount mismatches (`400`). Repeated event IDs are idempotently ignored (`{"status":"ignored",...}`).
```json
// Request
{
  "id": "evt_12345",
  "type": "payment.succeeded",
  "data": {
    "order_id": 101,
    "amount": 240.00
  }
}
// Response 200 OK (first delivery)
{
  "status": "processed",
  "event_id": "evt_12345",
  "order_id": 101,
  "payment_status": "PAID"
}
// Response 200 OK (duplicate event_id)
{
  "status": "ignored",
  "event_id": "evt_12345"
}
```

### Riders & Dispatch

#### `POST /api/riders/{id}/location` (`RIDER` only; token ID must match `:id`, not rate limited)
Writes only to Redis (`GEO` + `last_seen` sorted set) — never to MySQL — and fans out live `rider_location` and `eta` SSE events to any subscribed active orders.
```json
// Request
{
  "lat": 12.971,
  "lng": 77.592
}
// Response 200 OK
{
  "rider_id": 10,
  "lat": 12.971,
  "lng": 77.592,
  "updated_at": "2026-12-24T12:01:10Z"
}
```

#### `GET /api/riders/{id}/offers` (`RIDER` only; token ID must match `:id`)
Returns only `OPEN`, unexpired offers (checked against MySQL DB time).
```json
// Response 200 OK
{
  "offers": [
    { "offer_id": 55, "order_id": 101 }
  ]
}
```

#### `POST /api/riders/{id}/offers/{offerId}/accept` (`RIDER` only; token ID must match `:id`)
Atomically accepts the offer in a single `READ_COMMITTED` transaction. Returns `410 GONE` if expired (even if the expiry job has not run yet) or `409 CONFLICT` if already taken, not open, order not `READY`, or rider is at full capacity.
```json
// Response 200 OK
{
  "offer_id": 55,
  "order_id": 101,
  "rider_id": 10,
  "status": "ACCEPTED"
}
```

### Support

#### `POST /api/support/ask` (order's `CUSTOMER` or `ADMIN`, rate-limited 10/min per IP)
Always reads real data via three deterministic tools (`get_order_status`, `get_rider_and_eta`, `get_order_timeline`). Uses Gemini only to select/phrase the reply when `GEMINI_API_KEY` is set; otherwise falls back to a deterministic rule-based answer (`source: "fallback"`). Records `delay_reason` (`NO_RIDER_AVAILABLE`, `RESTAURANT_DELAY`, `PAYMENT_PENDING`, `RIDER_DELAY`, `OFFER_EXPIRED`, `UNKNOWN`) onto `order_events`.
```json
// Request
{
  "question": "Where is my order?",
  "order_id": 101
}
// Response 200 OK
{
  "order_id": 101,
  "answer": "Your order #101 is READY. Rider #10 is assigned, ETA about 3 min.",
  "delay_reason": "UNKNOWN",
  "tools_used": [
    "get_order_status",
    "get_rider_and_eta",
    "get_order_timeline"
  ],
  "source": "fallback",
  "data": {
    "status": "READY",
    "payment_status": "PAID",
    "rider_id": 10,
    "rider_location": { "lat": 12.971, "lng": 77.592 },
    "eta_seconds": 180
  }
}
```

## Dispatch Concurrency & Safety

### Accept Transaction Lock Order
Every transaction that touches dispatch tables acquires row locks in one strict order to prevent InnoDB deadlocks:

```text
ORDER row (orders)  ->  RIDER row (users)  ->  OFFER row (offers)
```

- **`acceptOffer`** (`READ_COMMITTED`): reads `(order_id, rider_id)` with a non-locking projection, then locks `order` -> locks `rider` -> locks fresh `offer` (`FOR UPDATE`). Checks expiry against MySQL DB time, order is `READY` and unassigned, and `active_orders < rider.capacity`.
- **`expireSingleOffer`** (`REQUIRES_NEW`, `READ_COMMITTED`): scans expired `OPEN` offer IDs without locks, then per offer locks `order` -> `rider` -> fresh `offer`, marks it `EXPIRED`, and re-enqueues a dispatch job if the order is still `READY` and unassigned.
- **`processNextJob`** (`READ_COMMITTED`): claims one row from `dispatch_jobs` using `FOR UPDATE SKIP LOCKED`, locks `order` -> locks only the single chosen `rider` -> inserts the new `offer`. Pending jobs for an already-assigned order are simply marked `DONE` on pickup by the worker (no cross-table delete/update from `acceptOffer`).

### How Double Assignment Is Prevented
1. **Single open offer per order in MySQL:** `offers` defines a stored generated column `open_order_id = IF(status = 'OPEN', order_id, NULL)` with `UNIQUE (open_order_id)` (`uk_offers_single_open_order`). At the database level, an order can never have two `OPEN` offers at the same time.
2. **One offer per `(order_id, rider_id)`:** `UNIQUE (order_id, rider_id)` (`uk_offers_order_rider`) prevents re-offering the same order to the same rider.
3. **Serialized check on `acceptOffer`:** Locking the `order` row before checking `order.rider_id == null` guarantees at most one rider wins parallel accepts.
4. **Capacity under load:** `processNextJob` counts `active_orders + open_unexpired_offers < rider.capacity` before creating an offer, and `acceptOffer` re-checks `active_orders < rider.capacity` under the `rider` row lock in `READ_COMMITTED` isolation (avoiding MySQL `REPEATABLE_READ` stale snapshots).
5. **No dropped orders:** If no eligible online rider is in range, the dispatch job is re-queued (`run_after = DB_NOW + retry_delay_seconds`) instead of being dropped.

## How SSE Tracking Works
- `GET /api/orders/{id}/track` opens a Spring `SseEmitter(0L)` and stores it in an **in-memory** `ConcurrentHashMap<Long, CopyOnWriteArrayList<SseEmitter>>` (valid for this single-instance deployment).
- Browsers cannot send custom headers on `EventSource`, so `JwtAuthFilter` accepts the JWT via either `Authorization: Bearer <jwt>` or `?token=<jwt>`.
- On subscribe, the server authorizes the caller (order's customer, restaurant, assigned rider, or `ADMIN`) and immediately sends a `snapshot` event containing `order_id`, `status`, `rider_id`, `rider_location`, and `eta_seconds`.
- After committed order status changes or rider assignments (`afterCommit`), the server pushes `status` and `eta` events.
- On every rider ping (`POST /api/riders/{id}/location`), the server skips DB lookups if no subscribers exist; otherwise it pushes `rider_location` and a recalculated `eta` event for each subscribed active order assigned to that rider.
- A scheduled task sends a `: heartbeat` SSE comment every **15 seconds**. Closed, timed-out, or errored emitters are automatically removed from memory.

## Assumptions
- **Cancellation rule:** Orders may only be cancelled from `PLACED` or `ACCEPTED`.
- **ETA formula:** `eta_seconds` is the straight-line (Haversine) distance divided by an assumed constant city speed of **25 km/h** — rider to restaurant before `PICKED_UP`, rider to customer delivery location on/after `PICKED_UP`, `0` on `DELIVERED`, and `null` when coordinates are missing or the order is `CANCELLED`.
- **Dispatch radius:** Nearest online rider search uses a **5 km** radius (`DISPATCH_RADIUS_KM=5.0`).
- **Offer timeout:** Offers expire after **30 seconds** (`DISPATCH_OFFER_TIMEOUT_SECONDS=30`), enforced against MySQL database time even if the expiry scheduler has not yet run.
- **Offline rider rule:** Riders with no location ping for **60 seconds** (`RIDER_OFFLINE_SECONDS=60`) are treated as offline and receive no offers.
- **Single app instance:** Both the in-memory SSE subscriber registry and the in-memory sliding-window rate limiter assume a single running instance.
- **Custom request schemas:** Request bodies for auth, orders, status updates, rider locations, and support follow the schemas documented above and in `/docs`.
