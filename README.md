# Tomato Dispatch Backend (Step 1)

Single-deployable Spring Boot backend for food delivery dispatch. Built step-by-step according to `AGENTS.md`.

## Live Deployment (Step 1)
- **Base URL:** https://tomato-api-production-25732b69.up.railway.app
- **OpenAPI / Swagger UI:** https://tomato-api-production-25732b69.up.railway.app/docs
- **Hosting:** Railway trial plan (`tomato-api` Java 21 Dockerfile + MySQL 8.4 + Redis 8.2) with `EVAL_ENABLED=true` and low-memory JVM flags (`-Xms64m -Xmx256m -XX:MaxMetaspaceSize=128m -XX:+UseSerialGC`).

## Tech Stack (Step 1)
- Java 21 bytecode target (Spring Boot 4.0.10, runs on JDK 21 and JDK 25)
- Maven Wrapper (`./mvnw`)
- MySQL 8.4 + Flyway migrations
- Redis 7 (ready for Step 3 rider GEO locations)
- Spring Security + JWT (HS256, >= 24h expiry)
- OpenAPI / Swagger UI at `/docs`

## Setup
1. Copy the env template and edit values (never commit `.env`):
   ```bash
   cp .env.example .env
   ```
2. Start MySQL and Redis:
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
With MySQL running (tests use a separate `tomato_test` database created automatically):
```bash
set -a && source .env && set +a
./mvnw test
```
By default, tests connect as `root` using `MYSQL_ROOT_PASSWORD` from `.env` (override with `TEST_DB_USER` / `TEST_DB_PASSWORD` if needed).

## Endpoints (Step 1)
- `POST /api/auth/register` — Public signup for `CUSTOMER`, `RESTAURANT`, or `RIDER` (`ADMIN` is rejected).
- `POST /api/auth/login` — Returns a Bearer JWT (`expires_in >= 86400` seconds).
- `GET  /api/auth/me` — Returns the signed-in user (any role).
- `GET  /api/admin/ping` — `ADMIN`-only role check endpoint.
- `POST /api/eval/actors` — Test hook (enabled only when `EVAL_ENABLED=true`, otherwise returns `404`). Saves `near.lat`/`near.lng` for eval restaurants and riders and skips BCrypt hashing (eval actors cannot log in with a password).

## Error Format
Every error response (including `400`, `401`, `403`, `404`, `409`, `500`) uses:
```json
{"error":{"code":"...","message":"...","details":[]}}
```

## Notes
- Secrets come strictly from environment variables (`JWT_SECRET`, `DB_PASSWORD`, `MYSQL_ROOT_PASSWORD`, `ADMIN_PASSWORD`, `WEBHOOK_SECRET`).
- `JWT_SECRET` must be at least 32 bytes for HS256.
- `JWT_EXPIRATION_SECONDS` must be at least `86400` (24 hours).

## Live Tracking & ETA (Step 4)
- `GET /api/orders/{id}/track` streams Server-Sent Events (`snapshot`, `status`, `rider_location`, `eta`) with a `: heartbeat` comment every 15 seconds.
- Browsers cannot send custom headers on `EventSource`, so this endpoint accepts the JWT via `Authorization: Bearer <token>` **or** `?token=<jwt>`.
- Subscribers are stored **in memory** because this deployment runs as a **single app instance**. Closed/errored connections are removed automatically.
- **ETA (`eta_seconds`)** is **straight-line (Haversine) distance divided by an assumed speed of 25 km/h** — rider to restaurant before pickup, and rider to customer on/after `PICKED_UP` (`0` on `DELIVERED`, `null` when coordinates are missing or the order is `CANCELLED`).
- `GET /api/orders/{id}` also returns `rider_location` and `eta_seconds` for polling.
