# Tomato dispatch backend: project rules

Deadline: about 24 Dec 2026. One developer who knows Java and MySQL.

## How to work
- Build one step at a time. Stop after each step and wait.
- After each step, run the tests, then explain the code in simple English.
- Keep code simple. No microservices, no Kafka, no extra layers.
- Do not invent requirements. If the spec is silent, say so and use the assumptions below.
- Never say something works unless you ran it.

## Stack
- Java 21, Spring Boot 3 or newer, Maven wrapper, one deployable
- MySQL 8 with Flyway migrations
- Redis (GEO) for rider locations
- SSE for tracking
- Docker Compose for MySQL and Redis, so it runs the same on any OS
- springdoc OpenAPI, served at /docs
- Secrets come from environment variables only. The repo is public.

## Problem
50,000 orders a day in one city. When food is ready, assign the nearest free rider within seconds.
No order goes to two riders. No rider exceeds capacity. Customers see the rider move live with an ETA.

## Required API
- POST /api/orders (Idempotency-Key header)
- POST /api/orders/:id/status
- GET  /api/orders/:id  (JSON includes id, status, total)
- GET  /api/orders/:id/track  (SSE)
- POST /api/riders/:id/location
- GET  /api/riders/:id/offers  -> {"offers":[{"offer_id","order_id"}]}
- POST /api/riders/:id/offers/:offerId/accept
- POST /api/payments/webhook
- POST /api/support/ask

## Test hooks (keep exactly)
- POST /api/eval/actors, enabled by an env flag.
  Request: {"riders":n,"restaurants":n,"customers":n,"near":{"lat","lng"},"rider_capacity":2}
  Response: {"riders":[{"id","token","capacity"}],"restaurants":[{"id","token"}],"customers":[{"id","token"}]}
- Webhook body: {"id","type":"payment.succeeded","data":{"order_id","amount"}}
  Header: X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>
  Deployed secret: whsec_aiopen_r2_test (set as an env variable)
  Verify on the raw body. Reject old timestamps (5 minutes) and repeated event ids.

## Mandatory
- M1: JWT roles customer, restaurant, rider, admin. Input validation. One error format.
- M2: PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED, plus cancellation rules. Only legal moves. Idempotent order creation.
- M3: Efficient location writes. Riders silent for 60 seconds go offline.
- M4: On READY, offer to the nearest available rider in a radius. 30 seconds to accept, else next rider. Safe in parallel.
- M5: Customer gets live location, status and ETA.
- M6: Signed, idempotent payment webhook. Order is accepted only after payment succeeds.
- M7: Support answers "where is my order?" and "why is it late?" using tool calls on real data. Never invent a status. Classify delay reasons for ops.

## Scoring
Auth/API 10, state machine 15, location 10, dispatch under load 20 (100 riders, 300 orders in 2 minutes),
tracking 15, webhook 10, AI support 10, tests/deploy/docs 10. Bonus +30 only after all of these work.

## Design
- Dispatch never runs inside an HTTP request. A MySQL jobs table is the queue (FOR UPDATE SKIP LOCKED).
- One open offer per order. Orders with no free rider are retried, never dropped.
- Accept runs in one transaction: lock the order row and rider row, check offer open and not expired
  (database time), order has no rider, rider active orders < capacity. Then assign.
- A late accept is rejected even if the timeout job has not run.
- Latest location in Redis. Do not write every ping to MySQL.
- ETA is straight-line distance divided by an assumed speed. Say this in the README.

## Assumptions (spec is silent, change if organisers answer)
- Cancel is allowed only from PLACED or ACCEPTED.
- Request bodies for orders, status, location, login and support are our own. Document them in /docs.

## Build order
1. Project setup, Docker Compose, login, roles, errors, test hooks. Deploy.
2. Orders, state rules, idempotency, payment webhook.
3. Rider locations, dispatch, race tests.
4. SSE tracking and ETA.
5. AI support.
6. Docs, README, simulator (200 orders, 100 moving riders).
