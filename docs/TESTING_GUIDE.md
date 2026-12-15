# Testing guide

## Test types and where they run

| Type | Where | Database | Command | Last verified result (2026-12-15) |
|---|---|---|---|---|
| **Unit** (no Spring, no DB) | `CheckoutCouponPricingTest`, `RateLimiterTest`, `frontend/src/format.test.ts` | none | `scripts\test.ps1 CheckoutCouponPricingTest` · `npm test` | 3 + 4 + 4 passed |
| **API integration** (full Spring context + MockMvc) | `ConnectOneApplicationTests` (12 tests) | PostgreSQL 17 (Testcontainers) | `scripts\test.ps1 ConnectOneApplicationTests` | 12 passed |
| **PostgreSQL concurrency & constraints** | `PostgresConcurrencyAndConstraintTests` (17 tests) | PostgreSQL 17 (Testcontainers) | `scripts\test.ps1 PostgresConcurrency*` | 17 passed |
| **Redis** | `RedisCacheTests` (2) | PostgreSQL + Redis 7 (Testcontainers) DB 15, and a dead port for the fail-open case | `scripts\test.ps1 RedisCacheTests*` | 2 passed |
| **Rate limiting** (full filter chain + real Redis) | `RateLimitTests` (3) | PostgreSQL + Redis 7 (Testcontainers) DB 14 | `scripts\test.ps1 RateLimitTests` | 3 passed |
| **Browser E2E** (real UI → API → PostgreSQL) | `frontend/e2e/journeys.mjs` (23 steps) | `connectone_dev` + dataset | `npm run e2e` | 23/23, 0 server 5xx |
| **Load** | `scripts/loadtest.mjs` | `connectone_dev` + dataset | `node scripts\loadtest.mjs` | see DEPLOYMENT_AND_OPERATIONS.md |

Total backend: **57 tests, 0 failures** (core 47, notification 8, gateway 2; `./mvnw -B verify`). **There are no H2 tests any more**: H2 hid three PostgreSQL-only
production bugs (TAKEOVER_AUDIT F1/F2), so the suite runs on the real engine.

## Microservice tests (added with the notification-service extraction)
| Test | Proves |
|---|---|
| `core-service` `OutboxTests` | event rolled back with its transaction; relay publishes with customer key + headers and marks rows; Kafka outage leaves rows unpublished and they are sent after recovery; a half-failed batch is re-sent; two relays at once send every row once and keep per-aggregate order; an older row held by another relay blocks only its own aggregate |
| `notification-service` `NotificationServiceTests` | event contract parsing (tolerates new fields, rejects missing ones); duplicate and 8-way concurrent redelivery create one row; customers see only their own notifications; JWT checks (missing/expired/tampered/wrong role) |
| `notification-service` `KafkaRoundTripTests` | real (in-JVM KRaft) Kafka: stored, redelivery deduplicated, foreign event types ignored, poison message lands on `.DLT` |
| `scripts\smoke-events.mjs` | live pipeline through the gateway: recharge -> pay -> Kafka -> notification-service (measured 1.2 s) |
Run one service: `.\scripts\test.ps1 -Service notification-service`. The notification tests use their own PostgreSQL container (database `connectone_notifications_test`).

## Test database safety

- Tests never use a local database. `TestDatabaseConfiguration` (one per service) starts a throw-away `postgres:17` container with
  Testcontainers, once per test JVM, and Flyway runs `clean` + `migrate` at every Spring context start. Only Docker is required.
- Profile `test` lives in `src/test/resources/application-test.yml` (never on the main classpath). The container credentials are
  test-only values in the test code; no environment variable or password is needed.
- The dev database and `ai-lab-postgres` are never touched by tests. `RedisCacheTests` starts its own `redis:7-alpine` container and
  uses logical DB 15 and key prefix `connectone-test:`.
- CI runs exactly the same `./mvnw -B verify` on GitHub's Docker-enabled runners.

## What the PostgreSQL tests prove

| Test | Guarantee |
|---|---|
| `concurrentRefundsNeverExceedThePaymentAmount` | 8 simultaneous ₹100 refunds on a ₹299 payment → exactly 2 succeed, total ₹200, the rest 400 |
| `duplicateCallbacksAreAppliedExactlyOnce` | 8 simultaneous identical callbacks → all answer 200, one `payment_callback`, one notification, recharge `SUCCEEDED` once |
| `sameIdempotencyKeyRechargeCreatesOnePaymentUnderConcurrency` | 6 racers with one key → exactly one recharge and one payment row |
| `onlyOneCustomerWinsTheSameSeat` | 10 customers, same seat → one booking, nine 409, one seat claim |
| `couponUsageLimitHoldsUnderConcurrentRedemption` | limit 3, 8 racers → 3 winners, losers fully rolled back |
| `concurrentRenewalsWithDistinctKeysCreateASinglePendingPayment` | subscription row lock serialises renewals |
| `databaseConstraintsRejectInvalidRows` | unique phone, payment parent CHECK, positive amount, status CHECK, FK RESTRICT, one coupon redemption per customer |
| `couponDiscountIsAppliedToThePaymentAndReleasedWhenPaymentFails` | ₹299 − 10 % = ₹269.10; failed payment gives the coupon back |
| `invalidCouponRollsBackTheWholeCheckout` | an invalid coupon leaves no recharge/payment rows |
| `staleInitiatedPaymentsExpireAndReleaseTheirBusinessRecords` | expiry job marks payment and recharge `EXPIRED` |
| Existing 12 | auth/roles/refresh revocation, OTP lockout, recharge→payment→refund→subscription, booking flow, streaming entitlement, ticket isolation, admin RBAC + coupon, seed fixture idempotency, Flyway from empty DB (6 migrations, 16 key tables) |

## Writing a new test

1. Prefer the concurrency-test style: create fixtures with `JdbcTemplate` (`customer()` helper), call the **service** directly, assert on the database.
2. Use `race(List<Callable<Object>>)` to release N threads at the same instant.
3. Never assert on timing; assert on invariants (counts, sums, statuses).
4. Keep tests independent: create fresh customers (random e-mail/phone), don't rely on rows from other tests.

## Browser E2E

Needs: API on 18080 with the large dataset loaded, `npm run dev` on 5173, Chrome (`E2E_BROWSER` to override the path), `E2E_PASSWORD`.
It registers a new customer through the real OTP flow, recharges (success and failure), requests a partial refund, subscribes, plays content,
books and cancels a seat, raises a ticket, then signs in as customer 1 (paginated 445-recharge history), a wrong-password case, and the admin
(dashboard, customer search/360, reconciliation, refund monitor, ticket note, plan/offer/catalogue/staff screens, audit log). It **fails** if any
API call returns 5xx. It writes data (new customer, a reconciliation) — re-seed to reset.

## Performance scenarios (expected outcomes)

`node scripts\loadtest.mjs --users 10 --seconds 12` (needs `LOADTEST_PASSWORD`). Expect zero errors; compare p50/p95 against the table in
DEPLOYMENT_AND_OPERATIONS.md. Scenarios worth running yourself: more users (`--users 30`), Redis on vs off for `/recharge-plans`, before/after an index.

## Coverage gaps
No frontend component tests, no contract tests, no security scanning (KNOWN_LIMITATIONS.md).
