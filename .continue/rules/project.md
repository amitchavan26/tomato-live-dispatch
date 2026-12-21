# Tomato Live: order dispatch and live tracking backend

Deadline: Sun 27 Dec 2026, 11:59 PM IST. Live link must stay up until 31 Jan.

## How to work with me

- I must understand every line: small steps, explain each, wait for my OK.
- Simplest solution. No extra features or abstractions.
- Each task has a test or expected output. Find root cause before fixing.
- Never invent APIs or library methods. Ask if the spec is unclear.
- Commit after each working step. Add a line to the AI usage log in README.md.
- Webhook secret: read from env var PAYMENT_WEBHOOK_SECRET.

## Stack (one deployable)

Java 21, Spring Boot (Web, Security, Validation, Data JPA, Data Redis), Flyway,
PostgreSQL, Redis (GEO + Streams), SSE, springdoc-openapi, JUnit 5 + Testcontainers.
Modules (packages): auth, order, rider, dispatch, tracking, payment, support.

## Required contract (keep exactly)

- POST /api/orders (header Idempotency-Key)
- POST /api/orders/:id/status
- POST /api/riders/:id/location (every 5 s)
- GET /api/riders/:id/offers -> {"offers":[{"offer_id","order_id"}]}
- POST /api/riders/:id/offers/:offerId/accept
- GET /api/orders/:id (includes id, status, total)
- GET /api/orders/:id/track (SSE)
- POST /api/payments/webhook
- POST /api/support/ask
- OpenAPI docs at /docs
- POST /api/eval/actors (enabled by env flag)
  in: {"riders":n,"restaurants":n,"customers":n,"near":{"lat","lng"},"rider_capacity":2}
  out: {"riders":[{"id","token","capacity"}],"restaurants":[{"id","token"}],"customers":[{"id","token"}]}

Webhook body: {"id","type":"payment.succeeded","data":{"order_id","amount"}}
Header: X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>
Webhook secret: read from env var PAYMENT_WEBHOOK_SECRET.

## Rules

- Roles: customer, restaurant, rider, admin (JWT). Validate input. One error format.
- States: PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED, plus CANCELLED.
- Payment must succeed before ACCEPTED.
- Same Idempotency-Key + customer returns the same order (unique constraint).
- Rider silent for 60 s is offline. Offer expires after 30 s, then next rider.
- Never two riders per order; never above rider capacity.
- AI support answers only from real order data via tool calls. Classify delay reasons for ops.

## Design

- Locations: Redis GEOADD, plus a sorted set of last-ping times to filter offline riders.
- Dispatch: after the READY transaction commits, publish to a Redis Stream. A worker offers
  the nearest online rider with free capacity who was not already offered this order.
- A scheduled sweeper expires old offers and re-queues READY orders that have no rider
  and no pending offer (also covers lost messages).
- One pending offer per order: partial unique index.
- Accept, in one DB transaction, with conditional updates:
  1. offer: PENDING and not expired -> ACCEPTED
  2. order: still READY and rider_id is null -> set rider_id
  3. rider: active_orders + 1 only if active_orders < capacity
     Any update touching 0 rows rolls back and returns 409.
- Capacity is released on DELIVERED or CANCELLED.
- Webhook: HMAC over raw bytes, constant-time compare, timestamp tolerance,
  unique event id, amount must equal order total.

## Assumptions to confirm

- Cancel: customer only while PLACED; restaurant/admin before PICKED_UP.
- Search radius 5 km; ETA = straight-line distance / 20 km/h.

## Open questions

- Exact request bodies for create order and status change.
- AI tool names: the brief says keep them exactly; get them from the full brief.
- LLM provider and hosting.

## Build order and success checks

1. (21-22 Dec) Skeleton, auth, orders, state machine, eval actors, first deploy.
   Check: illegal transition rejected; repeated key returns same order id.
2. (23) Locations, dispatch. Check: parallel accept test, zero double assignment.
3. (24) SSE, ETA, payments. Check: forged and replayed webhooks change nothing.
4. (25) AI support, simulator. Check: 100 riders, 300 orders in 2 minutes pass.
5. (26-27) README.md, ARCHITECTURE.md, fixes, submit. Check: live link works in incognito.
