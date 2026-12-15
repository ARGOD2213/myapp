# ConnectOne — knowledge-transfer guide

## 1. What the project does

ConnectOne is a simulated telecom and digital-services platform. Customers register, recharge mobile numbers, pay and get
refunds, buy streaming subscriptions, book seats and raise support tickets. Admins and support agents manage plans, coupons,
payments and tickets. It is a small microservice system: an **API gateway**, a **core-service** that owns the business data, and
a **notification-service** that receives events from core-service through **Kafka** using a **transactional outbox**.
All data is synthetic and the payment provider is simulated. It is also a training product: `docs/tickets` holds a backlog of
deliberately left bugs (see section 10).

| Part | Technology |
|---|---|
| Language / framework | Java 25 (CI), Spring Boot 4.1 (core, notification), Spring Boot 4.0 + Spring Cloud Gateway (gateway) |
| Web / security | Spring MVC, Spring Security, own HS256 JWT (`JwtTokenService`), BCrypt (cost 12) passwords |
| Database | PostgreSQL 17, one database per service, schema by Flyway, SQL through `JdbcTemplate` (JPA only for `RechargePlan`) |
| Messaging | Kafka (KRaft); transactional outbox in core-service; idempotent consumer, retries and dead-letter topic in notification-service |
| Cache | Optional Redis cache for the recharge-plan catalogue (fail-open, 5 minute TTL) |
| Tests | JUnit 5, AssertJ, Mockito, MockMvc, **Testcontainers** (PostgreSQL 17, Redis 7), embedded Kafka, vitest for the frontend |
| Frontend | React 18 + TypeScript + Vite (`frontend/`) |
| Delivery | Multi-stage Dockerfile, Docker Compose, GitHub Actions CI, Terraform for AWS (`infra/`) |

## 2. Architecture

```mermaid
flowchart LR
    B[Browser / React app] -->|/api/**| G[api-gateway :18080<br/>routing + X-Correlation-Id]
    G -->|/api/v1/notifications/**<br/>/api/v1/admin/notification-deliveries<br/>/api/v1/admin/notifications/**| N[notification-service :18082]
    G -->|every other /api/**| C[core-service :18081]
    C -->|business rows + outbox_event<br/>in one transaction| PC[(PostgreSQL<br/>connectone_dev)]
    C -.->|optional cache + rate-limit counters| R[(Redis)]
    PC -->|OutboxRelay polls<br/>unpublished rows| K{{Kafka<br/>connectone.events.v1}}
    K -->|NotificationEventListener| N
    K -.->|after 3 failed retries| DLT{{connectone.events.v1.DLT}}
    N --> PN[(PostgreSQL<br/>connectone_notifications)]
```

**api-gateway** (`services/api-gateway`). The single entry point. `application.yml` has two routes: the notification URLs go to
notification-service and everything else under `/api/**` goes to core-service. `CorrelationIdFilter` gives every request an
`X-Correlation-Id` (it keeps a safe one sent by the client, otherwise it makes a new one), so one user action can be followed
through every log. The gateway does not authenticate; each service checks the JWT itself.

**core-service** (`services/core-service`). Owns customers, identity, mobile numbers, recharges, payments, refunds,
subscriptions, bookings, streaming, support tickets, coupons and the admin back office. Each feature package follows
`controller -> service -> database`. When the customer should be told about something, the service calls
`NotificationService.enqueue(...)`, which writes a row into `outbox_event` **inside the same transaction** as the business change.

**OutboxRelay** (inside core-service). A scheduled job (every 500 ms) that reads unpublished outbox rows with
`FOR UPDATE SKIP LOCKED`, sends each to Kafka with the customer id as key, waits for the acknowledgement, and marks the row
published. Delivery is at-least-once.

**notification-service** (`services/notification-service`). Consumes `notification.requested` events and stores them in its own
database. The unique index on `(customer_id, idempotency_key)` makes repeated deliveries harmless. It also serves the
"my notifications" screen and the admin delivery screens.

**PostgreSQL**. Database per service: the two services never read each other's tables.

**Redis** (optional). Caches `GET /api/v1/recharge-plans` and, when rate limiting is on, holds the per-caller request counters
(section 7.1). If Redis is down, the API keeps answering from PostgreSQL and the limiter fails open (by default).

## 3. Project structure

```
services/
  api-gateway/                          Spring Cloud Gateway; routes in src/main/resources/application.yml
    gateway/CorrelationIdFilter         adds or forwards X-Correlation-Id, access log
  core-service/src/main/java/com/connectone/
    identity/      AuthController -> AuthService (+ OtpProvider/SimulatedOtpProvider, TokenService)
    customer/      CustomerController -> CustomerService -> CustomerRepository
                   SelfServiceController -> CustomerSelfService
    telecom/       RechargeController -> RechargeService (+ RechargeRepository)
                   RechargePlanController -> RechargePlanService -> RechargePlanRepository (JPA)
    payment/       PaymentController -> PaymentService (+ PaymentProvider/SimulatedPaymentProvider), PaymentExpiryJob
    subscription/  SubscriptionController -> SubscriptionService, SubscriptionExpiryJob
    booking/       BookingController -> BookingService
    streaming/     StreamingController -> StreamingService
    support/       SupportController -> SupportService
    admin/         AdminController -> AdminService, AdminOperationsController -> AdminOperationsService,
                   CouponController -> AdminService.redeem, CheckoutCouponService (coupon pricing at checkout)
    notification/  NotificationService (writes notification events to the outbox)
    common/
      config/      SecurityConfiguration, JwtAuthenticationFilter, JwtTokenService, ConnectOnePrincipal, DevelopmentSeedRunner
      outbox/      OutboxService (write), OutboxRelay (publish), KafkaTopicsConfiguration
      exception/   ApiException, ApiExceptionHandler (one JSON error format)
      cache/       CacheConfiguration (fail-open Redis), PlanCatalogueCache (evict after commit)
      audit/       AuditService           web/  CorrelationIdFilter, SystemStatusController
      database/    GeneratedKeySupport, JdbcRowSupport      metrics/  BusinessMetrics
      ratelimit/   RateLimiter (fixed-window counter in Redis), RateLimitFilter (429 + Retry-After)
  core-service/src/main/resources/db/migration/   V1..V8 Flyway scripts (V7 adds outbox_event, V8 one success per recharge)
  notification-service/src/main/java/com/connectone/notification/
    messaging/     NotificationEventListener (Kafka consumer), KafkaConsumerConfiguration (retries + DLT)
    service/       NotificationStore (all SQL), NotificationRequested (event contract)
    web/           NotificationController, ApiExceptionHandler, CorrelationIdFilter
    security/      JwtVerifier, SecurityConfiguration
frontend/src/      React app: customer/, admin/, api.ts, App.tsx
infra/             Terraform, nginx and observability config
docs/              deeper docs, events/ (event JSON schema), tickets/ (training backlog), INTERVIEW-NOTES.md
scripts/           dev-infra.ps1, start-all.ps1, test.ps1, smoke-events.mjs, seed-dataset.ps1, ...
```

## 4. Database

### core-service (`connectone_dev`)

| Table | Important columns | Indexes / constraints and WHY |
|---|---|---|
| `app_user` | email, password_hash, account_status, failed_login_attempts, locked_until | `email UNIQUE` stops duplicate accounts. The lockout columns are used by `AuthService.login`. |
| `app_role`, `app_permission`, `user_role`, `role_permission` | role_code, permission_code | Role-based access. The JWT carries roles and permissions. |
| `customer_profile` | user_id, phone_number, account_status | `user_id UNIQUE` (one profile per login), `phone_number UNIQUE`. |
| `mobile_number` | customer_id, phone_number, status, is_primary | `phone_number UNIQUE`. Partial unique index `uq_mobile_primary_per_customer` (`WHERE is_primary`) allows at most one primary number per customer. The row is locked by recharge and by disconnect. |
| `recharge_plan`, `subscription_plan` | plan_code, price, validity / billing days | `plan_code UNIQUE`, `price > 0` CHECK. |
| `recharge_transaction` | customer_id, mobile_number_id, plan_id, amount, status, idempotency_key | **`idempotency_key UNIQUE`**: a retried recharge can never create a second row. |
| `payment_record` | customer_id, recharge_id / booking_id / subscription_id, amount, status, idempotency_key, reconciliation_state | **`idempotency_key UNIQUE`**; a CHECK that exactly one business record is linked; `provider_reference UNIQUE`; **partial unique index `uq_payment_one_success_per_recharge (recharge_id) WHERE status = 'SUCCEEDED'`** (V8) = a recharge can never be charged twice successfully, whoever writes the row. Locked `FOR UPDATE` by confirm, refund and reconcile. |
| `payment_callback` | callback_id (primary key), payment_id, outcome | **Primary key on `callback_id`**: a provider callback is applied once, however often it arrives. |
| `refund_record` | payment_id, amount, status, idempotency_key | **`idempotency_key UNIQUE`**: a double-clicked refund creates one refund. |
| `customer_subscription`, `subscription_event` | status, starts_at, expires_at, version | CHECK `expires_at > starts_at`; index `idx_subscription_expiry (status, expires_at)` for the expiry job. |
| `booking_catalog_item`, `booking_record`, `booking_seat_claim` | seat_or_slot, idempotency_key | **`booking_seat_claim` primary key `(catalog_item_id, seat_or_slot)`**: two customers can never hold the same seat. `uq_booking_idempotency (customer_id, idempotency_key)` on bookings. |
| `offer`, `coupon`, `coupon_redemption` | usage_limit, usage_count | CHECK `usage_count <= usage_limit` (the database itself refuses over-use); **`UNIQUE (coupon_id, customer_id)`**: one use per customer. |
| `support_ticket`, `ticket_comment`, `ticket_history` | status, assigned_user_id, **version** | `version` is used for optimistic locking on assignment and status change. |
| `streaming_category`, `streaming_content`, `streaming_watch_history` (+ entitlement table) | | Entitlements link subscription plans to content categories. |
| `refresh_token`, `access_token_revocation`, `otp_challenge` | token_hash, revoked_at, expires_at | Refresh tokens are stored only as SHA-256 hashes (`token_hash UNIQUE`). |
| `outbox_event` | aggregate_id, event_type, payload (jsonb), correlation_id, published_at | Partial index `idx_outbox_unpublished (id) WHERE published_at IS NULL` keeps the relay's "what is left to send" query fast however big the table grows. |
| `audit_event`, `customer_activity` | actor, action, entity | Audit trail for admin actions and customer actions. |
| `notification_record` | | **Legacy** since V7 (now owned by notification-service); no longer written. |

### notification-service (`connectone_notifications`)

| Table | Important columns | Indexes / constraints and WHY |
|---|---|---|
| `notification_record` | customer_id, user_id, event_type, status, attempt_count, idempotency_key, next_attempt_at | **`uq_notification_idempotency (customer_id, idempotency_key)`** is the idempotent consumer: a re-delivered Kafka event is a no-op. Further indexes for the retry job and for "my notifications". |

## 5. API walkthrough

Every URL is what the browser calls on the gateway (`http://localhost:18080`). Errors always have one JSON shape,
`{timestamp, status, error, category, message, correlationId}`, built by `ApiExceptionHandler` and, for 401/403, by
`SecurityConfiguration.writeError` (which also adds `path`).

Who can call it: *public* = no token; *any user* = valid JWT; *customer* = valid JWT and a customer profile (the service answers
404 when there is none); *agent* = role SUPPORT_AGENT or ADMIN plus the named permission; *admin* = role ADMIN plus the named
permissions.

### 5.1 Identity (`AuthController` -> `AuthService`)

#### POST /api/v1/auth/register — public
Request `{"email":"ravi@example.com","password":"Str0ngPassword","firstName":"Ravi","lastName":"K","phoneNumber":"+919900000001"}`
-> 201 `{"challengeId":"...","message":"...","developmentOtp":"123456"}` (`developmentOtp` is filled only because
`connectone.otp.expose-code` is true in this simulated setup).
Flow: `AuthController.register()` -> `AuthService.register()` -> `app_user`, `customer_profile`, `user_role`, `otp_challenge`.
1. Bean Validation checks the email, password length 12-72 and the mix of upper case, lower case and digit.
2. 409 if the email or phone number already exists.
3. Creates the user as PENDING with a BCrypt hash, the customer profile, the CUSTOMER role and an OTP challenge (5 minutes).
- **Duplicates**: `app_user.email UNIQUE` and `customer_profile.phone_number UNIQUE`. If two registrations race, the second hits
  the constraint and `ApiExceptionHandler` turns it into 409.
- **Transaction**: one `@Transactional` method, so a failure rolls back all four inserts.

#### POST /api/v1/auth/verify-otp — public
Request `{"challengeId":"...","code":"123456"}` -> 200 `{accessToken, refreshToken, expiresInSeconds: 900, roles}`.
Flow: `AuthController.verifyOtp()` -> `AuthService.verifyOtp()` -> `otp_challenge` (`FOR UPDATE`), `app_user`, `refresh_token`.
- **Concurrency**: the challenge row is locked, so parallel guesses cannot get past the 5-attempt limit.

#### POST /api/v1/auth/login — public
Request `{"email":"...","password":"..."}` -> 200 tokens, or 401.
Flow: `AuthController.login()` -> `AuthService.login()` -> `app_user` (`FOR UPDATE`), `user_role`, `refresh_token`.
1. Locks the user row, so parallel wrong passwords cannot lose counter updates.
2. Wrong password -> `failed_login_attempts + 1`; at 5 the account is locked for 15 minutes.
3. Success -> counter reset, 15-minute access token and 30-day refresh token (stored as a hash).
- **Security**: the same 401 message for unknown email, wrong password and locked account, so emails cannot be enumerated.

#### POST /api/v1/auth/refresh — public (needs a refresh token)
Flow: `AuthController.refresh()` -> `AuthService.refresh()` -> `refresh_token` (`FOR UPDATE`).
- **Rotation and reuse detection**: each refresh revokes the old token and issues a new one. Presenting an already revoked token
  means it was stolen or replayed, so `revokeUserSessions` revokes **all** of the user's sessions and the call gets 401.

#### POST /api/v1/auth/logout — public (needs a refresh token) -> 204
Flow: `AuthController.logout()` -> `AuthService.logout()` -> revokes the refresh token and records the access tokens in
`access_token_revocation`. `JwtTokenService.validateAccessToken` checks that table on every core-service request, so a logged-out
token stops working at once in core-service (notification-service checks only the signature; see section 10).

Tests: `ConnectOneApplicationTests.enforcesAuthenticationRolesAndRefreshTokenRevocation`,
`enforcesOtpAttemptLimitAndTemporaryAccountLockout`, `logoutRevokesAccessAndRefreshTokenReuseRevokesRotatedAccess`,
`rejectsInvalidRegistrationInput`, `rejectsMissingExpiredTamperedTokensAndWrongRoles`.

### 5.2 Customer and self-service

| Endpoint | Who | Flow |
|---|---|---|
| GET /api/v1/customers/me | customer | `CustomerController.getMyProfile()` -> `CustomerService.getMyProfile()` -> `CustomerRepository` -> `customer_profile` |
| GET /api/v1/customers/me/activity | customer | `CustomerController.getMyActivity()` -> `CustomerService.getMyActivity()` -> `customer_activity` |
| GET /api/v1/customers | agent/admin + CUSTOMER_READ | `CustomerController.searchCustomers()` -> `CustomerService.search()` -> `customer_profile` (paged) |
| PUT /api/v1/customers/me | customer | `SelfServiceController.updateProfile()` -> `CustomerSelfService.updateProfile()` -> `customer_profile` |
| PUT /api/v1/mobile-numbers/{id}/primary | customer | `SelfServiceController.makePrimary()` -> `CustomerSelfService.makePrimary()` -> `mobile_number` |
| DELETE /api/v1/mobile-numbers/{id} | customer | `SelfServiceController.disconnect()` -> `CustomerSelfService.disconnect()` -> `mobile_number`, `recharge_transaction` |
| GET /api/v1/refunds/me | customer | `SelfServiceController.myRefunds()` -> `CustomerSelfService.myRefunds()` -> `refund_record` joined with `payment_record` |
| POST /api/v1/coupons/validate | customer | `SelfServiceController.validateCoupon()` -> `CheckoutCouponService.quote()` (price preview, no writes) |

- **makePrimary**: locks all of the customer's `mobile_number` rows first, then clears and sets the flag. The partial unique index
  `uq_mobile_primary_per_customer` is the last guard.
- **disconnect**: selects the number with `WHERE id = ? AND customer_id = ? FOR UPDATE`, so another customer's number is 404 and
  nothing about its recharges leaks. Then it refuses with 409 if a recharge is PENDING or PROCESSING. `RechargeService.initiate`
  locks the same row, so a recharge cannot start between the check and the update.
  Test: `PostgresConcurrencyAndConstraintTests.numbersCanOnlyBeDisconnectedByTheirOwnerAndNotDuringARecharge`.

### 5.3 Recharge plans and recharges

#### GET /api/v1/recharge-plans?query=&maxPrice=&maxValidityDays=&minDataAllowanceMb= — public
Flow: `RechargePlanController.getAvailablePlans()` -> `RechargePlanService.searchAvailable()` (`@Cacheable`) ->
`RechargePlanRepository.searchAvailable()` (JPQL) -> `recharge_plan`.
- **Caching**: with `spring.cache.type=redis` (env `CONNECTONE_CACHE_TYPE`) results are cached for 5 minutes, keyed by all four
  filters. Admin plan changes call `PlanCatalogueCache.evictRechargePlansAfterCommit()`, which evicts **after commit**; evicting
  earlier would let a concurrent reader put the old rows back.
- **Failure**: Redis down -> the `CacheConfiguration` error handler logs it and the request is served from PostgreSQL.
  Tests: `RedisCacheTests` (a real Redis container, and a dead port).

#### GET /api/v1/mobile-numbers and POST /api/v1/mobile-numbers — customer
Request `{"phoneNumber":"+919900000002"}` -> 201.
Flow: `RechargeController.listMobileNumbers()/addMobileNumber()` -> `RechargeService.listMobileNumbers()/addMobileNumber()` ->
`mobile_number`, `customer_activity`. A duplicate phone number hits `mobile_number.phone_number UNIQUE` -> 409.

#### POST /api/v1/recharges — customer
Request `{"mobileNumberId":12,"planId":2,"idempotencyKey":"rk-6f1c2a9e","couponCode":null}` -> 201
`{"id":..,"paymentId":..,"mobileNumberId":12,"planCode":"...","amount":299.00,"status":"PENDING",...}`.
Flow: `RechargeController.initiate()` -> `RechargeService.initiate()` -> `CheckoutCouponService.applyToPayment()` ->
`mobile_number`, `recharge_plan`, `recharge_transaction`, `payment_record`, `coupon`, `coupon_redemption`, `customer_activity`.
1. The customer profile must be ACTIVE (else 403).
2. Locks the mobile number row `FOR UPDATE`, checks it belongs to the caller (else 404) and is ACTIVE (else 409).
3. Loads the active plan (else 404).
4. **Idempotency check**: same key and same request -> returns the first recharge without new rows; same key but another number
   or plan -> 409.
5. Inserts the recharge (PENDING) and the payment (INITIATED, key `recharge-` + SHA-256 of the client key), applies the coupon,
   writes customer activity.
- **Duplicate requests**: retries for the same number wait on the row lock and then find the committed recharge; the UNIQUE on
  `recharge_transaction.idempotency_key` covers the remaining cases. Test: `sameIdempotencyKeyRechargeCreatesOnePaymentUnderConcurrency`
  (6 parallel calls -> all succeed, one recharge, one payment).
- **Transaction**: one `@Transactional`; an invalid coupon throws and rolls back the recharge and payment too
  (`invalidCouponRollsBackTheWholeCheckout`). `CheckoutCouponService.applyToPayment` uses `Propagation.MANDATORY`, so it can only
  run inside the caller's transaction.
- **Coupon concurrency**: the coupon row is locked `FOR UPDATE`, the limit is checked and `usage_count` incremented; the CHECK
  `usage_count <= usage_limit` backs it up. Test: `couponUsageLimitHoldsUnderConcurrentRedemption`.

#### GET /api/v1/recharges/me?page=&size= — customer
Flow: `RechargeController.history()` -> `RechargeService.history()` -> `recharge_transaction` joined with plan and payment.

### 5.4 Payments and refunds (`PaymentController` -> `PaymentService`)

#### POST /api/v1/payments/{paymentId}/confirm — customer
The simulated provider callback. Request `{"callbackId":"cb-2f9a71d0","outcome":"SUCCEEDED"}` -> 200 payment.
Flow: `PaymentController.confirm()` -> `PaymentService.confirm()` -> `SimulatedPaymentProvider` -> `payment_record`
(`FOR UPDATE`), `payment_callback`, then `updateLinkedBusinessStatus()` -> `updateRecharge()` / `updateSubscription()` /
`updateBooking()`, `CheckoutCouponService.release()` on failure, `notifyPaymentOutcome()` -> `outbox_event`.
1. Locks the payment row; another customer's payment is 404, so ids cannot be probed.
2. **Callback idempotency**: a known `callbackId` returns the current state (same payment and outcome) or 409 (reused for something
   else). `payment_callback.callback_id` is the primary key.
3. The payment must be INITIATED (else 409).
4. Records the callback, sets SUCCEEDED or FAILED (`updatePaymentStatus()`), and moves the linked record with **guarded updates**
   (`... WHERE status = 'PENDING'`). 0 rows changed -> 409 and the whole confirmation rolls back.
   If another payment of the same recharge is already SUCCEEDED, the V8 unique index rejects the UPDATE;
   `updatePaymentStatus()` catches the `DuplicateKeyException` and answers **409 "This recharge already has a successful payment"**.
5. Writes the notification event into the outbox with a deterministic idempotency key.
- **Duplicates under concurrency**: `duplicateCallbacksAreAppliedExactlyOnce` sends 8 identical callbacks in parallel -> all 200,
  one `payment_callback` row, one outbox event.
- **Two payments, one recharge**: `twoPaymentsOfOneRechargeConfirmedInParallelGiveExactlyOneSuccess` creates a second INITIATED
  payment for the same recharge and confirms both in parallel -> exactly one 200 and one 409, one SUCCEEDED row. When the two
  UPDATEs race, PostgreSQL makes the second wait for the first transaction (the unique index entry is "in doubt") and then raises the
  violation. `databaseRejectsASecondSuccessfulPaymentForTheSameRecharge` proves a plain SQL insert is rejected too (no Java involved).
- **Transaction**: payment status, business status, coupon release and outbox event commit together or not at all.

#### POST /api/v1/payments/{paymentId}/refunds — customer
Request `{"amount":100.00,"reason":"changed my mind","idempotencyKey":"refund-8d2c11aa"}` -> 201 refund.
Flow: `PaymentController.refund()` -> `PaymentService.refund()` -> `insertRefund()`, `markPaymentRefundedAndReverseLinkedRecord()`
(full refund only), `NotificationService.enqueue()` -> `payment_record`, `refund_record`, linked record, `outbox_event`.
1. Locks the payment row `FOR UPDATE`; ownership check (404).
2. **Idempotency**: same key, payment and amount -> returns the first refund; same key with a different amount -> 409.
3. Only SUCCEEDED payments can be refunded (409).
4. **Balance check**: refunds so far + requested amount must not exceed the payment (400 "exceeds the remaining payment balance").
5. Inserts the refund. On a full refund the payment becomes REFUNDED and the recharge is REVERSED, the subscription CANCELLED or
   the booking REFUNDED (seat released). Notification event to the outbox.
- **Concurrency on the balance**: the payment row lock makes parallel refunds run one after the other, each seeing the previous
  refunds. Test: `concurrentRefundsNeverExceedThePaymentAmount` (8 x 100 against 299 -> exactly 2 succeed).
- **Double click**: `sameIdempotencyKeyRefundIsAppliedOnceUnderConcurrency` (6 parallel identical requests -> one refund, one event)
  and `refundIdempotencyKeyReusedWithADifferentAmountIsRejected`.

#### GET /api/v1/payments/me — customer; GET /api/v1/payments?status= — agent/admin + PAYMENT_MONITOR
Flow: `PaymentController.myPayments()/monitor()` -> `PaymentService.history()/monitor()` -> `payment_record`.

#### Background job: PaymentExpiryJob
Every minute it takes INITIATED payments older than the expiry time with `FOR UPDATE SKIP LOCKED` (two instances never process the
same row), expires them and releases the linked seat, recharge and coupon.
Test: `staleInitiatedPaymentsExpireAndReleaseTheirBusinessRecords`.

### 5.5 Subscriptions (`SubscriptionController` -> `SubscriptionService`)

| Endpoint | Who | Flow and interview angles |
|---|---|---|
| GET /api/v1/subscriptions/plans | any user | `plans()` -> active rows of `subscription_plan` |
| POST /api/v1/subscriptions | customer | `purchase()` -> locks the `customer_profile` row (so the "already subscribed?" check cannot race), idempotency through the payment key `subscription-` + SHA-256, 409 for a second PENDING/ACTIVE subscription of the same plan, inserts `customer_subscription` (PENDING) and `payment_record` (INITIATED), applies the coupon. |
| POST /api/v1/subscriptions/{id}/renew | customer | `renew()` -> locks the subscription row, idempotent per key, refuses while a renewal payment is already INITIATED. Test: `concurrentRenewalsWithDistinctKeysCreateASinglePendingPayment`. |
| POST /api/v1/subscriptions/{id}/cancel | customer | `cancel()` -> locked row, status to CANCELLED, auto-renew off. |
| GET /api/v1/subscriptions/{id}/entitlement | customer | `entitlement()` -> ACTIVE, inside the date window and paid. |
| GET /api/v1/subscriptions/me | customer | `history()` |

`SubscriptionExpiryJob` expires due subscriptions (rows locked `FOR UPDATE`, in batches) and sends reminder events through the outbox.

### 5.6 Bookings (`BookingController` -> `BookingService`)

| Endpoint | Who | Flow |
|---|---|---|
| GET /api/v1/bookings/catalogue?type=&query=&location= | any user | `catalogue()` -> `booking_catalog_item` |
| GET /api/v1/bookings/catalogue/{itemId}/availability | any user | `availability()` -> capacity minus `booking_seat_claim` rows |
| POST /api/v1/bookings | customer | `create()` -> see below |
| GET /api/v1/bookings/me | customer | `history()` |
| POST /api/v1/bookings/{bookingId}/cancel | customer | `cancel()` -> PENDING: payment FAILED and booking CANCELLED; CONFIRMED: refund row, payment REFUNDED, booking REFUNDED; seat claim deleted; outbox event |

`POST /api/v1/bookings` request `{"catalogItemId":5,"seatOrSlot":"7","idempotencyKey":"bk-1a2b3c4d","couponCode":null}`:
1. Locks the catalogue item, checks the idempotency key (same key -> same booking; same key for another seat -> 409), checks the
   schedule is in the future and the seat is within capacity.
2. Inserts `booking_record` (PENDING) and `booking_seat_claim`; a duplicate key on the seat primary key becomes 409.
3. Inserts the INITIATED payment and applies the coupon.
- **Concurrency**: the primary key `(catalog_item_id, seat_or_slot)` is the real guard. Test: `onlyOneCustomerWinsTheSameSeat`
  (10 customers race for one seat -> exactly 1 wins).

### 5.7 Streaming (`StreamingController` -> `StreamingService`)

| Endpoint | Who | Controller.method -> service method |
|---|---|---|
| GET /api/v1/streaming/content | any user | `catalogue()` -> `catalogue()` |
| GET /api/v1/streaming/content/{contentId} | any user | `details()` -> `details()` |
| POST /api/v1/streaming/content/{contentId}/play | customer | `play()` -> `play()`: progress must be within the content length (400), needs an ACTIVE, paid, in-window subscription entitled to the content's category (403), writes `streaming_watch_history` |
| GET /api/v1/streaming/history/me | customer | `history()` -> `watchHistory()` |
| POST /api/v1/streaming/admin/content | admin + PLAN_MANAGE | `create()` -> `createContent()` (role checked by `requireAdmin`) |
| PUT /api/v1/streaming/admin/content/{contentId} | admin + PLAN_MANAGE | `update()` -> `updateContent()` |

Test: `enforcesStreamingEntitlementsAndSupportTicketIsolation`.

### 5.8 Support tickets (`SupportController` -> `SupportService`)

| Endpoint | Who | Controller.method -> service method |
|---|---|---|
| POST /api/v1/support/tickets | customer | `create()` -> `create()`: `support_ticket` (OPEN), `ticket_history`, outbox event |
| GET /api/v1/support/tickets/me | customer | `myTickets()` -> `customerTickets()` |
| GET /api/v1/support/tickets?status=&priority=&category=&page=&size=&sort= | agent + SUPPORT_MANAGE | `search()` -> `search()`; `sort` goes through a fixed `switch` to a column name, so it cannot inject SQL |
| GET /api/v1/support/tickets/{id} | own customer or agent | `details()` -> `details()`; customers never see internal comments |
| GET /api/v1/support/tickets/{id}/history | own customer or agent | `history()` -> `history()` |
| POST /api/v1/support/tickets/{id}/comments | own customer or agent | `comment()` -> `comment()`; ticket locked, CLOSED -> 409 |
| PUT /api/v1/support/tickets/{id}/assignment | agent + SUPPORT_MANAGE | `assign()` -> `assign()` |
| PUT /api/v1/support/tickets/{id}/status | agent + SUPPORT_MANAGE | `transition()` -> `transition()` |

- **403 vs 404**: the role is checked in the controller (`requireCustomer`, `requireAgent`, `requireCustomerOrAgent` -> 403).
  Ownership is checked in the SQL, so another customer's ticket is 404.
- **Optimistic locking**: the assignment body `{"agentUserId":7,"expectedVersion":3}` and status body
  `{"status":"RESOLVED","expectedVersion":3}` accept the `version` the agent's screen loaded. `assign()` runs
  `UPDATE ... WHERE id = ? AND version = ?`; 0 rows means someone else changed the ticket -> 409. `transition()` locks the row
  `FOR UPDATE` (requests at the same instant run one after the other) **and** compares `expectedVersion` (this protects a decision
  made on an old screen, which a row lock cannot do because the lock ends with each request). Without `expectedVersion` the old
  last-write-wins behaviour stays. Test: `ticketUpdatesWithAStaleVersionAreRejected` (5 agents on version 0 -> 1 wins, 4 get 409).
- **State machine**: the allowed transitions are listed in `transition()` (OPEN -> IN_PROGRESS/WAITING, ..., RESOLVED -> CLOSED).

### 5.9 Coupons

| Endpoint | Who | Flow |
|---|---|---|
| POST /api/v1/coupons/redeem | customer | `CouponController.redeem()` -> `AdminService.redeem()`: coupon `FOR UPDATE`, active window and limit checks, insert `coupon_redemption`, `usage_count + 1` |
| POST /api/v1/coupons/validate | customer | see 5.2 |

`UNIQUE (coupon_id, customer_id)` turns a second redemption into 409.

### 5.10 Admin back office

`AdminController` requires role ADMIN and **all** of CUSTOMER_MANAGE, PLAN_MANAGE, SUPPORT_MANAGE and PAYMENT_MONITOR
(class-level `@PreAuthorize`). Every write is `@Transactional` and writes an `audit_event` row through `AuditService`.

| Endpoint | AdminController.method -> AdminService.method | Tables |
|---|---|---|
| GET /api/v1/admin/recharge-plans | `rechargePlans()` -> `rechargePlans()` | recharge_plan |
| POST /api/v1/admin/recharge-plans | `createRechargePlan()` -> `createRechargePlan()` | recharge_plan, cache evicted after commit |
| PUT /api/v1/admin/recharge-plans/{planId} | `updateRechargePlan()` -> `updateRechargePlan()` | recharge_plan, cache evicted after commit |
| GET /api/v1/admin/subscription-plans | `subscriptionPlans()` -> `subscriptionPlans()` | subscription_plan |
| POST /api/v1/admin/subscription-plans | `createSubscriptionPlan()` -> `createSubscriptionPlan()` | subscription_plan |
| PUT /api/v1/admin/subscription-plans/{planId} | `updateSubscriptionPlan()` -> `updateSubscriptionPlan()` | subscription_plan |
| GET /api/v1/admin/offers | `offers()` -> `offers()` | offer, coupon |
| POST /api/v1/admin/offers | `createOffer()` -> `createOffer()` | offer |
| POST /api/v1/admin/offers/{offerId}/coupons | `createCoupon()` -> `createCoupon()` | coupon |
| PUT /api/v1/admin/offers/{offerId}/active | `setOfferActive()` -> `offerActive()` | offer |
| PUT /api/v1/admin/coupons/{couponId}/active | `setCouponActive()` -> `couponActive()` | coupon |
| GET /api/v1/admin/support-agents | `supportAgents()` -> `supportAgents()` | app_user, user_role |
| POST /api/v1/admin/support-agents | `createSupportAgent()` -> `createSupportAgent()` | app_user, user_role |
| PUT /api/v1/admin/support-agents/{userId}/status | `updateSupportAgent()` -> `supportAgentStatus()` | app_user |
| POST /api/v1/admin/users/{userId}/roles | `assignUserRole()` -> `userRole()` | user_role |
| DELETE /api/v1/admin/users/{userId}/roles/{roleId} | `removeUserRole()` -> `removeUserRole()` | user_role |
| GET /api/v1/admin/roles | `roles()` -> `rolesAndPermissions()` | app_role, role_permission |
| POST /api/v1/admin/roles/{roleId}/permissions | `assignPermission()` -> `rolePermission()` | role_permission |
| DELETE /api/v1/admin/roles/{roleId}/permissions/{permissionId} | `removePermission()` -> `removeRolePermission()` | role_permission |
| PUT /api/v1/admin/customers/{customerId}/status | `updateCustomerStatus()` -> `customerStatus()` | customer_profile, app_user |
| GET /api/v1/admin/bookings | `bookings()` -> `bookings()` | booking_record |
| GET /api/v1/admin/audit | `audit()` -> `audit()` | audit_event |

`AdminOperationsController` -> `AdminOperationsService`. ADMIN = role ADMIN + CUSTOMER_MANAGE + PLAN_MANAGE; MONITOR = role ADMIN
or SUPPORT_AGENT + PAYMENT_MONITOR.

| Endpoint | Who | Controller.method -> service method |
|---|---|---|
| GET /api/v1/admin/dashboard | ADMIN | `dashboard()` -> `dashboard()` |
| GET /api/v1/admin/customers/{customerId} | agent/admin + CUSTOMER_READ | `customer()` -> `customerDetail()` |
| GET /api/v1/admin/payments | MONITOR | `payments()` -> `payments()` (paged, filters) |
| POST /api/v1/admin/payments/{paymentId}/reconcile | ADMIN | `reconcile()` -> `reconcile()` |
| GET /api/v1/admin/refunds | MONITOR | `refunds()` -> `refunds()` |
| GET /api/v1/admin/permissions | ADMIN | `permissions()` -> `permissions()` |
| GET /api/v1/admin/streaming-content | ADMIN | `streamingContent()` -> `streamingContent()` |
| PUT /api/v1/admin/streaming-content/{id} | ADMIN | `updateStreamingContent()` -> `updateStreamingContent()` |
| GET /api/v1/admin/booking-items | ADMIN | `bookingItems()` -> `bookingItems()` |
| POST /api/v1/admin/booking-items | ADMIN | `createBookingItem()` -> `createBookingItem()` |
| PUT /api/v1/admin/booking-items/{id} | ADMIN | `updateBookingItem()` -> `updateBookingItem()` |

**Reconcile** (body `{"outcome":"SUCCEEDED","note":"bank statement"}`): locks the payment, refuses if it is not waiting for
reconciliation (409) or is a subscription payment (422), sets the outcome, moves the recharge or booking with guarded updates,
releases the coupon on failure, and writes an outbox event and an audit row. A double click finds the payment already reconciled
and gets 409. Reconciling a payment as SUCCEEDED when its recharge already has another successful payment hits the V8 unique
index and answers 409 "reconcile this payment as FAILED" (no double charge is recorded). Tests:
`protectsAdminOperationsAndRedeemsCouponsOnce`, `reconcilingASecondPaymentOfAPaidRechargeAsSucceededIsRejected`.

### 5.11 System

| Endpoint | Who | Flow |
|---|---|---|
| GET /api/v1/system/status | public | `SystemStatusController.status()`: service name and time, no database call |
| GET /actuator/health on each service port | public | Spring Boot Actuator; the gateway does not route `/actuator` |

### 5.12 notification-service (`NotificationController` -> `NotificationStore`)

| Endpoint | Who | Controller.method -> store method |
|---|---|---|
| GET /api/v1/notifications/me | CUSTOMER | `mine()` -> `history()`: the caller's newest 200 rows |
| POST /api/v1/notifications/{id}/read | CUSTOMER | `markRead()` -> `markRead()`: `UPDATE ... WHERE id = ? AND user_id = ?`; another user's id -> 404 |
| GET /api/v1/admin/notification-deliveries?status=&page=&size= | ADMIN/SUPPORT_AGENT + PAYMENT_MONITOR | `deliveries()` -> `deliveries()` (paged) |
| GET /api/v1/admin/notifications/summary | same | `summary()` -> `summaryByStatus()` |
| POST /api/v1/admin/notifications/retry | ADMIN | `retry()` -> `retryFailed()` (rows under `MAX_ATTEMPTS` = 5) |

Kafka side, `NotificationEventListener.on()` -> `NotificationStore.accept()`:
1. Ignores records whose `event-type` header is not `notification.requested` (other events may share the topic).
2. Parses the JSON into `NotificationRequested`, which rejects a missing type, message or idempotency key.
3. `INSERT ... ON CONFLICT (customer_id, idempotency_key) DO NOTHING RETURNING id`: atomic dedup, no check-then-insert race.
4. New row -> `deliver()` (simulated provider, row locked `FOR UPDATE`). Duplicate -> counted and skipped.
- **Retries and DLT**: `KafkaConsumerConfiguration` retries a failing record 3 times with back-off 1 s, 2 s, 4 s and then
  publishes it to `connectone.events.v1.DLT`, so one bad record does not block the partition. Unparseable or invalid payloads
  skip the retries because they can never succeed.
- **Offsets** are committed only after the listener has processed the record, so a crash re-delivers it and step 3 absorbs the duplicate.
- Tests: `KafkaRoundTripTests.storesEventsDeduplicatesRedeliveriesIgnoresForeignTypesAndParksPoisonMessages`,
  `NotificationServiceTests.redeliveringTheSameEventCreatesOneNotification`, `concurrentDuplicateDeliveriesStillCreateOneRow`.
- **Security**: `JwtVerifier` checks signature, algorithm and expiry only. It does **not** check token revocation (deferred, see
  "Why notification-service does not check revocation" below).

#### Why notification-service does not check revocation (deferred on purpose)
The revocation store that exists is the `access_token_revocation` table **inside core-service's own database** (`connectone_dev`),
read by `JwtTokenService.validateAccessToken()`. notification-service cannot reach it without breaking a rule of the design:
- reading core's table directly = two services sharing one database (notification-service has its own `connectone_notifications`);
- calling core-service on every request (introspection) = a new endpoint plus a synchronous dependency: if core-service is slow
  or down, notifications stop too;
- a shared Redis deny-list = a new store and a new dependency in notification-service (it has no Redis client today).
So the gap is accepted and bounded: a logged-out access token keeps working **only on the notification endpoints above** and only
until it expires (**at most 15 minutes**, the access-token lifetime). Disabling an account has the same window there. The planned
fix is training ticket CO-0070 (asymmetric signing with a JWKS endpoint plus an explicit revocation strategy).

## 6. Kafka topics and event flow

| Topic | Producer | Consumer | Key | Headers |
|---|---|---|---|---|
| `connectone.events.v1` (3 partitions, created by `KafkaTopicsConfiguration`) | core-service `OutboxRelay` | notification-service `NotificationEventListener` | customer id | `event-type`, `correlation-id` |
| `connectone.events.v1.DLT` | notification-service error handler | operators (manual replay) | same | original plus exception headers |

Event `notification.requested`, schema `docs/events/notification-requested.v1.json`. Producers: `PaymentService`,
`BookingService`, `SupportService`, `AdminOperationsService` and the subscription jobs, all through `NotificationService.enqueue()`
-> `OutboxService.publish()`.

```mermaid
sequenceDiagram
    participant S as PaymentService.confirm
    participant DB as PostgreSQL (core)
    participant R as OutboxRelay
    participant K as Kafka
    participant L as NotificationEventListener
    participant N as PostgreSQL (notifications)
    S->>DB: BEGIN; update payment + recharge; INSERT outbox_event; COMMIT
    loop every 500 ms
        R->>DB: SELECT ... WHERE published_at IS NULL ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED
        R->>DB: any OLDER unpublished row of the same customer outside my batch? then skip that customer this run
        R->>K: send(key = customer id) and wait for the ack (acks=all, idempotent producer)
        R->>DB: UPDATE outbox_event SET published_at = now()
    end
    K->>L: record (may arrive more than once)
    L->>N: INSERT ... ON CONFLICT (customer_id, idempotency_key) DO NOTHING
```

Why each step:
- **Outbox write in the same transaction** (`OutboxService.publish` is `Propagation.MANDATORY`): no event without the business
  change and no business change without the event. Test: `OutboxTests.eventIsWrittenInTheCallersTransactionAndRolledBackWithIt`.
- **Publisher retry**: when Kafka is down the send fails, the relay's transaction rolls back, the rows stay unpublished and the next
  run sends them; the API is not affected. Test: `OutboxTests.kafkaOutageLeavesRowsUnpublishedAndTheyAreSentAfterRecovery`.
- **At-least-once**: a failure in the middle of a batch also rolls back the `published_at` of rows Kafka already has, so they are
  sent again and the consumer deduplicates them. Test: `OutboxTests.failureInTheMiddleOfABatchResendsTheWholeBatchAtLeastOnce`.
- **Several core-service instances, no double send**: `OutboxRelay.claimOldestUnpublishedRows()` uses `FOR UPDATE SKIP LOCKED`,
  so a row locked by one relay is skipped by the others, and once that relay commits the row is already published.
- **Several instances, per-customer order** (`OutboxRelay.publishBatch()` + `oldestUnpublishedRowOutsideBatch()`): `SKIP LOCKED`
  alone would let relay B send customer 7's event #150 while relay A is still sending #5. So after claiming, a relay looks for an
  older unpublished row of the same aggregate that is NOT in its batch (= held by another relay). If there is one, it skips that
  aggregate (and its later rows) in this run. Each send waits for Kafka's ack before the row is marked published, so the older event
  is in Kafka before the newer one can go. Key = aggregate id (customer id) -> one partition -> Kafka keeps that order.
- **What is guaranteed**: per aggregate, the first copy of each event reaches the partition in id order, with any number of relays;
  no row is sent by two relays at once. **What is not**: order across aggregates; order of two transactions of the same customer
  that commit in the opposite order of their ids (a row is invisible until its transaction commits); and no duplicates: after a
  half-failed batch the consumer can see 5, 6, 5, 6 (the repeats are dropped by the idempotency key). Consumer-side retries (DLT)
  can also reorder delivery inside notification-service.
- Tests: `OutboxTests.twoRelaysRunningAtTheSameTimeSendEachRowOnceAndKeepPerAggregateOrder` (two relays, batch size 5, forced to
  overlap: 48 rows sent exactly once, per-aggregate order kept) and `relaySkipsAnAggregateWhoseOlderEventIsHeldByAnotherRelay`
  (an older row locked by another transaction blocks only its own aggregate).

## 7. Cross-cutting concerns

- **Security flow**: `JwtAuthenticationFilter` reads `Authorization: Bearer ...`. No header -> anonymous, and protected URLs answer
  **401** through the authentication entry point. An invalid, expired or revoked token -> 401 at once. A valid token -> roles become
  `ROLE_*` authorities and permissions are added as they are. Missing role or permission -> **403** (`@PreAuthorize` or the
  controller's `require...` checks). Another customer's data -> **404** from the ownership condition in the service SQL.
- **Errors**: `ApiException(status, message)` for business errors. `ApiExceptionHandler` maps validation errors to 400,
  `DataIntegrityViolationException` (unique, check, foreign key) to 409, and anything unexpected to 500 with a generic message
  (the stack trace stays in the log).
- **Transactions**: service write methods are `@Transactional`, read methods `readOnly = true`. An exception rolls back everything
  in the method, outbox rows and coupon redemptions included.
- **Caching**: only the public recharge-plan catalogue; fail-open; evicted after commit (5.3).
- **Rate limiting** (core-service, `common/ratelimit`): see 7.1.
- **Logging and audit**: log lines carry `correlationId` and `userId` from the MDC. Admin actions go to `audit_event`, customer
  actions to `customer_activity`. `BusinessMetrics` counters and the gauge `connectone.outbox.pending` are exposed on
  `/actuator/prometheus`.
- **Configuration**: secrets come only from environment variables (`CONNECTONE_DB_PASSWORD`, `CONNECTONE_JWT_SECRET`, ...;
  `.env.example` lists names only). `CONNECTONE_OUTBOX_RELAY`, `CONNECTONE_CACHE_TYPE` and `CONNECTONE_SEED_ENABLED` switch
  features on and off.

### 7.1 Rate limiting (`RateLimitFilter` -> `RateLimiter` -> Redis)

**Where and why there**: in core-service, not the gateway. The gateway has no Redis client, and adding one would be a new
dependency; core-service already has Spring Data Redis for the catalogue cache. All `/api/**` traffic to core-service passes
through it. notification-service endpoints (routed by the gateway directly to that service) are **not** limited.

**Flow** for every `/api/**` request (switched on with `CONNECTONE_RATE_LIMIT_ENABLED=true`; docker-compose sets it):
1. `SecurityConfiguration.securityFilterChain()` puts `RateLimitFilter` right after `JwtAuthenticationFilter`, so the caller is
   already known. (It is created with `new`, not as a bean, so Spring Boot does not also register it as a servlet filter.)
2. `RateLimitFilter.doFilterInternal()` picks the bucket and limit:
   `/api/v1/auth/**` -> `auth:<client IP>` with `auth-limit` (20/min, the brute-force brake for login and OTP);
   valid token -> `user:<user id>` with `user-limit` (120/min); other anonymous calls -> `ip:<client IP>` with `anonymous-limit` (60/min).
3. `RateLimiter.check()` computes the window number (`now / window-seconds`) and runs two Redis commands on the key
   `connectone:rate-limit:<bucket>:<window>`: `SET key 0 EX window+1 NX` (create the counter **with** its expiry, so it can never
   live forever) and `INCR key` (atomic, so parallel requests on several instances never lose a count).
4. Count above the limit -> **429** with `Retry-After: <seconds left in the window>` and the usual JSON error body
   (`category: RATE_LIMITED`); the counter `connectone.rate_limit.rejected{bucket_type}` goes up. Otherwise the request goes on.

**Interview angles**
- **Algorithm**: fixed window. Simple and one key per caller per window; the known weakness is a burst at the window edge
  (up to 2x the limit across two adjacent windows). A sliding window or token bucket would fix that at the cost of a Lua script.
- **Concurrency**: no read-modify-write in Java; `INCR` is atomic inside Redis, so the count is exact across instances.
- **Redis down**: `fail-open: true` (default) -> requests are **allowed** (a limiter outage must not be an API outage);
  `fail-open: false` -> **503** with `Retry-After`. After a Redis error the limiter skips Redis for `redis-retry-seconds` (10 s),
  so requests do not each wait for the 300 ms Redis connect timeout.
- **Client IP**: `request.getRemoteAddr()`. With `server.forward-headers-strategy: framework` that comes from `X-Forwarded-For`,
  which only a trusted proxy should set; behind the gateway, per-IP buckets are only as good as the forwarded header.
- **Tests**: `RateLimiterTest` (window maths, Retry-After, fail-open with back-off, fail-closed 503, disabled = no Redis call),
  `RateLimitTests` (real Redis + full filter chain: anonymous 429 with Retry-After, separate auth limit, per-user budget across IPs).

## 8. How to run

Prerequisites: JDK 25, Docker, Node 22.

```powershell
.\scripts\dev-infra.ps1                     # PostgreSQL :5434, Redis :6380, Kafka :9092 (containers)
.\scripts\start-all.ps1                     # gateway :18080 + core :18081 + notification :18082 on the host
cd frontend; npm install; npm run dev       # http://localhost:5173
docker compose up -d --build                # or the whole stack in containers: http://localhost:8081
node scripts\smoke-events.mjs               # end to end: recharge -> outbox -> Kafka -> notification
.\scripts\seed-dataset.ps1 -Reset           # optional large synthetic dataset (needs CONNECTONE_SEED_PASSWORD)
```
More detail: [docs/LOCAL_SETUP.md](docs/LOCAL_SETUP.md) and [docs/LOCAL_ENVIRONMENTS.md](docs/LOCAL_ENVIRONMENTS.md).

## 9. How to test

```bash
./mvnw -B verify          # every module; Docker must be running (Testcontainers starts PostgreSQL 17 and Redis)
./mvnw -B -pl services/core-service test -Dtest=PostgresConcurrencyAndConstraintTests
cd frontend && npm test   # vitest
```
No local database or password is needed: `TestDatabaseConfiguration` starts one PostgreSQL container per test JVM and Flyway
rebuilds the schema for each Spring context. CI (`.github/workflows/ci.yml`) runs the same `./mvnw -B verify`, the frontend
checks and the Docker image builds.

| Claim | Test that proves it |
|---|---|
| Outbox row commits and rolls back with the business change | `OutboxTests.eventIsWrittenInTheCallersTransactionAndRolledBackWithIt` |
| Relay publishes in order, key = customer, marks rows published | `OutboxTests.relayPublishesInOrderWithTheCustomerAsKeyAndMarksRowsPublished` |
| Kafka outage does not break the API; rows are retried | `OutboxTests.kafkaOutageLeavesRowsUnpublishedAndTheyAreSentAfterRecovery` |
| At-least-once when a batch fails half-way | `OutboxTests.failureInTheMiddleOfABatchResendsTheWholeBatchAtLeastOnce` |
| Two relays: no double send, per-aggregate order kept | `OutboxTests.twoRelaysRunningAtTheSameTimeSendEachRowOnceAndKeepPerAggregateOrder`, `relaySkipsAnAggregateWhoseOlderEventIsHeldByAnotherRelay` |
| Consumer dedup, foreign events ignored, poison message to DLT | `KafkaRoundTripTests`, `NotificationServiceTests.redeliveringTheSameEventCreatesOneNotification`, `concurrentDuplicateDeliveriesStillCreateOneRow` |
| Event contract matches what core publishes | `NotificationServiceTests.parsesTheExactEventCorePublishesAndToleratesNewFields`, `rejectsPayloadsMissingRequiredFields` |
| Refunds never exceed the payment | `PostgresConcurrencyAndConstraintTests.concurrentRefundsNeverExceedThePaymentAmount` |
| Refund idempotency | `sameIdempotencyKeyRefundIsAppliedOnceUnderConcurrency`, `refundIdempotencyKeyReusedWithADifferentAmountIsRejected` |
| Payment callback idempotency | `duplicateCallbacksAreAppliedExactlyOnce` |
| Recharge idempotency | `sameIdempotencyKeyRechargeCreatesOnePaymentUnderConcurrency` |
| One successful payment per recharge (DB rule, 409) | `twoPaymentsOfOneRechargeConfirmedInParallelGiveExactlyOneSuccess`, `databaseRejectsASecondSuccessfulPaymentForTheSameRecharge`, `reconcilingASecondPaymentOfAPaidRechargeAsSucceededIsRejected` |
| One seat, one customer | `onlyOneCustomerWinsTheSameSeat` |
| Coupon limit under concurrency; rollback on a bad coupon | `couponUsageLimitHoldsUnderConcurrentRedemption`, `invalidCouponRollsBackTheWholeCheckout` |
| One pending renewal | `concurrentRenewalsWithDistinctKeysCreateASinglePendingPayment` |
| Optimistic locking | `ticketUpdatesWithAStaleVersionAreRejected` |
| Disconnect ownership and race | `numbersCanOnlyBeDisconnectedByTheirOwnerAndNotDuringARecharge` |
| Database constraints | `databaseConstraintsRejectInvalidRows` |
| Payment expiry releases records | `staleInitiatedPaymentsExpireAndReleaseTheirBusinessRecords` |
| 401 vs 403, roles, refresh rotation, logout | `ConnectOneApplicationTests.enforcesAuthenticationRolesAndRefreshTokenRevocation`, `logoutRevokesAccessAndRefreshTokenReuseRevokesRotatedAccess` |
| OTP attempt limit and account lockout | `ConnectOneApplicationTests.enforcesOtpAttemptLimitAndTemporaryAccountLockout` |
| Business flows end to end | `ConnectOneApplicationTests.processesRechargePaymentRefundAndSubscriptionTransitions`, `protectsSeatReservationsAndProcessesBookingPaymentAndCancellation` |
| Redis cache, eviction, fail-open | `RedisCacheTests.servesTheCatalogueFromRedisUntilItIsEvicted`, `theApiFailsOpenAndServesFromPostgres` |
| Gateway correlation id | `CorrelationIdFilterTest` |
| Gateway starts with the real application.yml and routes; `/api/**` is forwarded, other paths are not | `GatewayStartupTests` |
| Rate limiting: 429 + Retry-After, per user / per IP / auth buckets, Redis-down behaviour | `RateLimitTests`, `RateLimiterTest` |

## 10. Not implemented / known limits

- **Rate limiting is basic**: fixed window (edge bursts up to 2x), only in core-service (notification-service endpoints are not
  limited), not per route, off by default outside docker-compose, and per-IP buckets trust `X-Forwarded-For`.
- **notification-service does not check token revocation (deferred)**: the only revocation store is a table in core-service's own
  database, so checking it would mean a shared database, a synchronous call per request or a new Redis dependency (section 5.12).
  A logged-out access token still works on notification endpoints until it expires (at most 15 minutes); core-service rejects it
  immediately. Planned fix: training ticket CO-0070.
- **Outbox ordering** is per aggregate only, and only by commit-visible id: two transactions of one customer that commit in the
  opposite order of their ids can be published in commit order. While one relay holds an older event of a customer, the other relays
  skip that customer, so a slow relay delays that customer's later events (by design).
- **The outbox table is never cleaned up**; the partial index keeps the relay fast.
- **One successful payment per recharge is enforced by V8, with one exception**: a database that already contains duplicate
  successful payments cannot get the index, so V8 only logs a WARNING there and creates nothing. The synthetic training dataset
  (`scripts/dataset/large_dataset.sql`) drops the index on purpose, because it simulates history from before the rule (ticket
  CO-0015). Several FAILED/EXPIRED attempts per recharge are still allowed, and a REFUNDED payment does not count as a success.
- **`version` columns** on other tables are incremented, but only support tickets use them for optimistic locking; everything else
  relies on row locks and status-guarded updates.
- **Simulated providers**: payments, OTP delivery and notification delivery are fakes.
- **Redis has no circuit breaker**: while Redis is down each cached call still waits for the 300 ms connect timeout.
- **CD is switched off**: `.github/workflows/cd.yml` only runs when the repository variable `ENABLE_CD` is `true`; AWS is not set up.
- **Training backlog bugs left on purpose** ([docs/tickets/JIRA_BACKLOG.md](docs/tickets/JIRA_BACKLOG.md)), for example: CO-0027
  phone number normalisation, CO-0028 an expired subscription is set ACTIVE on renew before payment, CO-0029 two coupon redemption
  paths conflict, CO-0030 a started booking can still be refunded in full, CO-0031 ticket search returns no total count, CO-0032
  the payment monitor returns a fixed 200 rows.

## Algorithms used

Every row names the real class and method that runs it (grep the name to jump there). Paths are under `services/`.

| Algorithm / technique | Where (class.method) | Why this one | Alternatives, best to worst for this case | Complexity |
|---|---|---|---|---|
| Fixed-window rate limit in Redis (`SET NX EX` then `INCR`, key per caller per window) | `RateLimiter.check`, `RateLimiter.incrementCounter`, called from `RateLimitFilter`; Redis-down rule in `RateLimiter.redisDownDecision` | `INCR` is atomic, so every core-service instance shares one count | Fixed window (simple, shared) > sliding window log in a sorted set (no edge burst, more memory) > token bucket in Lua (smooth, more code) > per-instance counter (limit x instances) | O(1) per request |
| Transactional outbox + relay with `FOR UPDATE SKIP LOCKED` | `OutboxRelay.relay`, `OutboxRelay.claimOldestUnpublishedRows`, `OutboxRelay.sendAndWaitForAck` | Business row and event commit in one DB transaction; SKIP LOCKED lets several relays work without sending a row twice | Outbox > dual write to DB and Kafka (lost or ghost events) > CDC with Debezium (no polling, one more system) | O(batch) per poll; index on unpublished rows |
| Per-aggregate ordering (Kafka key = aggregate id; skip an aggregate whose older row is locked elsewhere) | `OutboxRelay.oldestUnpublishedRowOutsideBatch`, key set from `aggregate_id` in `OutboxRelay.relay` | Same customer's events land on one partition, in order | Key by aggregate > round-robin partitions (no order) > single partition (order, no scale) | O(batch) |
| Consumer retry with exponential backoff, then dead-letter topic | `KafkaConsumerConfiguration` (`ExponentialBackOff(1000, 2.0)`, `DeadLetterPublishingRecoverer` to `<topic>.DLT`) | Transient errors get time to clear; a bad record does not block the partition | Exponential backoff + DLT > fixed backoff (hammers a sick dependency) > infinite retry (partition stuck) > drop (data loss) | O(retries) per bad record |
| Idempotent consumer: `INSERT ... ON CONFLICT (customer_id, idempotency_key) DO NOTHING` | `NotificationStore.accept` from `NotificationEventListener.on` | At-least-once delivery becomes effectively-once storage, atomically, even with two consumers | Unique key + ON CONFLICT > select-then-insert (race) > in-memory seen set (lost on restart) | O(log n) index |
| Delivery retry with attempt cap and next-attempt time; row lock so manual and scheduled retry never double-send | `NotificationStore.retryScheduled`, `NotificationStore.retryFailed`, `NotificationStore.deliver` (`FOR UPDATE`) | Simple, visible in the table, capped at `MAX_ATTEMPTS` | DB-driven retry > retry inside the listener (blocks the partition) > no retry | O(batch) |
| Idempotency keys with UNIQUE constraints (same key + same body returns the first result; different body = 409) | `RechargeService.initiate` / `findRechargeByIdempotencyKey`, `PaymentService.refund` / `findRefund`, `PaymentService.confirm` / `findCallback` | Client retries and duplicate provider callbacks never create a second recharge, refund or status change | Client key + unique index > server-side dedup window > none (double charge) | O(log n) |
| Derived child key: `"recharge-" + SHA-256(key)` | `RechargeService.initiate`, `RechargeService.sha256` | Payment key is deterministic from the recharge key and fits the column | Hash-derived key > random key (breaks idempotency on retry) | O(key length) |
| Pessimistic row locks (`SELECT ... FOR UPDATE`) | `RechargeService.initiate` (mobile number row), `PaymentService.confirm` / `refund` via `findPayment(id, true)`, `PaymentService.updateSubscription`, `AuthService.verifyOtp`, `AuthService.login`, `AuthService.refresh`, `AuthService.logout`, coupon lock in `CheckoutCouponService.loadCoupon(code, true)` | Money and token rows: correctness first, short transactions keep waits small | Pessimistic lock > optimistic `@Version` + retry (better when conflicts are rare) > no lock (double refund, double OTP use) | O(1) per row, waits under contention |
| Batch claim of stale payments with `FOR UPDATE SKIP LOCKED LIMIT 100` | `PaymentExpiryJob.expireStalePayments` | Many instances can run the job; each takes different rows | SKIP LOCKED > leader election / ShedLock (one runner) > no locking (double expiry) | O(batch) |
| Seat claim by UNIQUE constraint (insert into `booking_seat_claim`, `DuplicateKeyException` = taken) | `BookingService.create`; free seats listed by `BookingService.availability` | The DB guarantees one booking per seat with no lock held across the request | Unique-constraint claim > `FOR UPDATE` on the item (serialises all seats) > check-then-insert (double booking) | O(log n) insert; availability O(capacity) |
| Atomic counter for coupon usage (`usage_count = usage_count + 1`, release with `GREATEST(x - 1, 0)`) | `CheckoutCouponService.applyToPayment`, `CheckoutCouponService.release` | No lost update when two checkouts use one coupon | Atomic SQL update > read-modify-write in Java (lost updates) | O(1) |
| Login lockout after repeated failures (`failed_login_attempts`, `locked_until`) | `AuthService.login` | Slows password guessing per account | Lockout > IP-only throttle (shared NAT) > nothing | O(1) |
| Refresh tokens stored as SHA-256 hash; OTP compared in constant time | `AuthService.hash`, `AuthService.refresh`, `AuthService.verifyOtp` (`MessageDigest.isEqual`) | A leaked table holds no usable token; constant-time compare avoids timing leaks | Hash + constant-time > store raw (leak = takeover) > `String.equals` (timing side channel) | O(n) |
| OTP and ids from `SecureRandom` / `UUID.randomUUID` | `AuthService.register` (challenge id), `SimulatedOtpProvider.generateCode` | Unpredictable codes and challenge ids | SecureRandom > `Random` (predictable) | O(1) |
| HMAC-SHA256 JWT (HS256), signed in core, verified in notification-service | `JwtTokenService.issueAccessToken` / `JwtTokenService.validateAccessToken` (`JwtTokenService.sign` uses `HmacSHA256`), `JwtVerifier` | Two services in one trust zone share one secret | HS256 here > RS256 (better when many services verify: no shared secret) > opaque tokens + introspection call | O(token size) |
| BCrypt password hashing, cost 12 | `SecurityConfiguration.passwordEncoder` (`BCryptPasswordEncoder(12)`) | Slow salted hash, cost tunable | BCrypt > Argon2 (memory-hard, more tuning) > SHA-256 (too fast) | ~2^12 rounds per check |
| Cache-aside on recharge plans, cache errors logged and ignored | `RechargePlanService.searchAvailable` (`@Cacheable(RECHARGE_PLANS)`, Redis, `time-to-live: 5m` in `application.yml`), `CacheConfiguration.errorHandler` | Plans are read-mostly; a cache outage falls back to the DB instead of failing | Cache-aside with error handler > fail on cache error > no cache | O(1) hit |
| Offset pagination with stable tie-breaker (`ORDER BY <col>, id DESC LIMIT ? OFFSET ?`) | `CustomerRepository.search`, `RechargeService.history`, admin audit list in `AdminService` | Page numbers for admin screens; `id` tie-breaker keeps pages stable | Offset (fine at this size) > keyset/cursor (fast deep pages, no page numbers) | O(offset + size) |
| Search with case-insensitive `LIKE` | `CustomerRepository.search`, `BookingService.catalogue` | Small tables, no extra service | `LIKE` > Postgres full-text / trigram index (scales, ranks) > Elasticsearch (best, another system) | O(n) scan |
| Gateway routing by path to a fixed service URL | `api-gateway` `application.yml` routes (`CORE_SERVICE_URL`, `NOTIFICATION_SERVICE_URL`) | One URL per service; the platform (Docker/K8s Service) spreads load across replicas | Platform load balancing > client-side `lb://` with discovery (more moving parts) | O(1) |

Concepts explained in depth: ARGOD2213/system-design (private), docs/01-load-balancing.md, docs/03-rate-limiting.md, docs/05-resilience.md, docs/06-caching.md, docs/12-concurrency-and-locking.md, docs/13-idempotency.md, docs/14-distributed-transactions.md, docs/15-messaging-and-queues.md, docs/17-unique-ids.md

## Further reading

[docs/INTERVIEW-NOTES.md](docs/INTERVIEW-NOTES.md) (questions and answers) · [SYSTEM_OVERVIEW](docs/SYSTEM_OVERVIEW.md) ·
[ARCHITECTURE](docs/ARCHITECTURE.md) · [DATABASE_DESIGN](docs/DATABASE_DESIGN.md) · [API_REFERENCE](docs/API_REFERENCE.md) ·
[MICROSERVICES](docs/MICROSERVICES.md) · [TESTING_GUIDE](docs/TESTING_GUIDE.md) · [DEBUGGING_PLAYBOOK](docs/DEBUGGING_PLAYBOOK.md) ·
[DEPLOYMENT_AND_OPERATIONS](docs/DEPLOYMENT_AND_OPERATIONS.md) · [DEVOPS_AWS](docs/DEVOPS_AWS.md) ·
[KNOWN_LIMITATIONS](docs/KNOWN_LIMITATIONS.md) · [GIT_WORKFLOW](docs/GIT_WORKFLOW.md) · [CONTRIBUTING](CONTRIBUTING.md).
`docs/_ANSWER_KEY.md` contains the root causes of the training tickets; open it only after attempting them.

## Safety

ConnectOne uses only its own containers. Never touch `ai-lab-postgres` (5433). All data is synthetic.
