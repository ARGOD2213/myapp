# ConnectOne — interview notes

Short answers grounded in this codebase. Each answer names the class, table or test to open when asked "show me".
The full endpoint walkthrough is in the [README](../README.md).

## Transactional outbox

**Q: Why an outbox instead of calling Kafka from the service method?**
Writing to the database and to Kafka are two separate systems with no shared transaction. If the service commits and then Kafka
fails, the event is lost; if it sends first and the commit fails, a notification goes out for something that never happened.
With the outbox the event is just another row (`outbox_event`) written in the same database transaction as the business change.

**Q: How do you guarantee the outbox row is in the same transaction?**
`OutboxService.publish()` is `@Transactional(propagation = MANDATORY)`: it throws if there is no transaction already open, so a
caller cannot accidentally write the event on its own. Test: `OutboxTests.eventIsWrittenInTheCallersTransactionAndRolledBackWithIt`
(the business change fails -> the outbox row is gone too).

**Q: How does the event reach Kafka?**
`OutboxRelay` runs every 500 ms: `SELECT ... FROM outbox_event WHERE published_at IS NULL ORDER BY id LIMIT 100
FOR UPDATE SKIP LOCKED`, sends each row with `kafka.send(...).get(5, SECONDS)` (key = customer id, headers `event-type` and `correlation-id`),
then sets `published_at`. The partial index `idx_outbox_unpublished` keeps that query cheap.

**Q: What happens when Kafka is down?**
The send throws, the relay's transaction rolls back, the rows stay unpublished and the next run tries again. Customers can still
recharge and pay because the API never talks to Kafka directly. The gauge `connectone.outbox.pending` shows the backlog.
Test: `OutboxTests.kafkaOutageLeavesRowsUnpublishedAndTheyAreSentAfterRecovery`.

**Q: Is it exactly-once?**
No, at-least-once. If row 1 was sent and row 2 fails, the whole batch rolls back, so row 1 is sent again next time. The same
happens if the relay crashes after Kafka acknowledged but before the commit. The consumer must therefore be idempotent.
Test: `OutboxTests.failureInTheMiddleOfABatchResendsTheWholeBatchAtLeastOnce`.

**Q: Why `SKIP LOCKED`?**
With several core-service instances each relay locks the rows it is sending; others skip them instead of waiting or sending them
twice. On its own that could reorder one customer's events (relay B sends #150 while relay A still sends #5), so the relay also
checks for an older unpublished row of the same aggregate outside its batch and skips that aggregate for this run
(`OutboxRelay.oldestUnpublishedRowOutsideBatch()`). Test: `twoRelaysRunningAtTheSameTimeSendEachRowOnceAndKeepPerAggregateOrder`.

**Q: How is ordering kept?**
The record key is the customer id, so all of one customer's events land on one partition (the topic has 3) and are read in order.
The relay sends one row at a time and waits for the ack, and never overtakes an older row of the same customer held by another relay.
Not guaranteed: order across customers, order of two transactions that commit in the opposite order of their ids, and no duplicates
(a half-failed batch is re-sent, so 5, 6, 5, 6 is possible; the consumer drops repeats by idempotency key).

## Consumer side: duplicates, retries, dead letters

**Q: How do you handle duplicate events?**
`NotificationStore.accept()` does `INSERT ... ON CONFLICT (customer_id, idempotency_key) DO NOTHING RETURNING id` against the unique
index `uq_notification_idempotency`. No row returned = duplicate = skip. It is one atomic statement, so two consumers handling the
same event at the same moment cannot both insert (a "check if exists, then insert" would have that race).
Tests: `NotificationServiceTests.redeliveringTheSameEventCreatesOneNotification`, `concurrentDuplicateDeliveriesStillCreateOneRow`,
`KafkaRoundTripTests`.

**Q: Where does the idempotency key come from?**
The producer builds it from the business fact, for example `payment-<id>-SUCCEEDED` in `PaymentService.notifyPaymentOutcome()`. The
same fact always gives the same key, whichever retry produced the event.

**Q: How do consumer retries work?**
`KafkaConsumerConfiguration` sets a `DefaultErrorHandler` with exponential back-off (1 s, 2 s, 4 s, 3 retries). After that the record
goes to `connectone.events.v1.DLT` so the partition is not blocked. Invalid JSON and invalid payloads are not retried (they would
fail forever). Auto-commit is off, so the offset moves only after the listener has finished; a crash means a redelivery, which the
unique index absorbs.

**Q: What about events the service does not understand?**
The listener reads the `event-type` header and ignores anything that is not `notification.requested`, so other producers can share
the topic. New JSON fields are tolerated (`parsesTheExactEventCorePublishesAndToleratesNewFields`).

## Idempotent APIs

**Q: How is a double-clicked recharge handled?**
The client sends an `idempotencyKey`. `RechargeService.initiate()` locks the mobile number row, then looks the key up: same key and
same request -> the first result is returned; same key with a different number or plan -> 409. `recharge_transaction.idempotency_key`
and `payment_record.idempotency_key` are UNIQUE, so even a path the code did not foresee cannot create a second row.
Test: `sameIdempotencyKeyRechargeCreatesOnePaymentUnderConcurrency` (6 parallel calls, one recharge, one payment).

**Q: Refunds?**
Same pattern: `refund_record.idempotency_key` is UNIQUE; `PaymentService.refund()` returns the earlier refund for the same key and
amount and rejects the same key with another amount (409). Tests: `sameIdempotencyKeyRefundIsAppliedOnceUnderConcurrency`,
`refundIdempotencyKeyReusedWithADifferentAmountIsRejected`.

**Q: Can one recharge be charged twice?**
Not successfully. The service already guards it (the payment row is locked, the recharge moves with `WHERE status = 'PENDING'`), and
since V8 the database guards it too: the partial unique index `uq_payment_one_success_per_recharge` on `payment_record(recharge_id)
WHERE status = 'SUCCEEDED'` allows only one SUCCEEDED row per recharge. Partial, because failed or expired attempts must still be
allowed. If two payments of one recharge are confirmed at the same moment, PostgreSQL makes the second UPDATE wait for the first
transaction, then raises a unique violation; `PaymentService.updatePaymentStatus()` turns it into 409 and the whole confirmation
rolls back. Tests: `twoPaymentsOfOneRechargeConfirmedInParallelGiveExactlyOneSuccess`,
`databaseRejectsASecondSuccessfulPaymentForTheSameRecharge`.

**Q: Why does V8 not fail when duplicates already exist?**
Failing would stop the application from starting on such a database. V8 checks first; with duplicates it logs a WARNING and creates
nothing, so the clean-up (CO-0015) has to happen before the index is created by hand. The training dataset drops the index on
purpose because it simulates data from before the rule.

**Q: Payment provider callbacks arrive twice. What then?**
`payment_callback.callback_id` is the primary key. `PaymentService.confirm()` locks the payment, checks the callback id first and
returns the current state for a repeat. Test: `duplicateCallbacksAreAppliedExactlyOnce` (8 parallel identical callbacks).

**Q: Why return 200 with the first result instead of 409 for a repeat?**
The client usually retries because it never saw the first answer (timeout). Returning the original result lets it carry on; 409 is
kept for a key reused for a different request, which is a client bug.

## Concurrency and locking

**Q: How do you stop two refunds from exceeding the payment amount?**
`PaymentService.refund()` reads the payment with `SELECT ... FOR UPDATE`. Parallel refunds for the same payment queue on that row
lock, and each one sums the refunds already made before deciding. Test: `concurrentRefundsNeverExceedThePaymentAmount` (8 x 100
against 299 -> exactly 2 succeed, the rest get 400).

**Q: Pessimistic or optimistic — when which?**
Pessimistic (`FOR UPDATE`) where a check and a write must happen inside one request and conflicts are likely: refund balance,
coupon usage limit, mobile number during recharge or disconnect, login failure counter, OTP attempts. Optimistic (a `version`
column) where a person looks at data, thinks, and then submits; a database lock cannot be held across that time. ConnectOne uses
optimistic locking for support tickets: `SupportService.assign()` runs `UPDATE ... WHERE id = ? AND version = ?` and 0 rows means
409. Test: `ticketUpdatesWithAStaleVersionAreRejected`.

**Q: What are "guarded updates"?**
`UPDATE recharge_transaction SET status = ? WHERE id = ? AND status = 'PENDING'`. If another request already moved the record, 0
rows change and the code throws 409, which rolls the whole transaction back. It is a cheap state-machine check that needs no
separate read.

**Q: Where do database constraints act as the last line of defence?**
`booking_seat_claim` primary key `(catalog_item_id, seat_or_slot)` (one seat, one customer: `onlyOneCustomerWinsTheSameSeat`),
CHECK `usage_count <= usage_limit` on coupons (`couponUsageLimitHoldsUnderConcurrentRedemption`), `UNIQUE (coupon_id, customer_id)`,
the partial unique index `uq_mobile_primary_per_customer`, and the idempotency-key UNIQUEs. `ApiExceptionHandler` turns any
`DataIntegrityViolationException` into 409.

**Q: How do background jobs avoid processing the same row twice?**
`PaymentExpiryJob` selects with `FOR UPDATE SKIP LOCKED`, so several instances share the work without overlap.

**Q: Is there a deadlock risk?**
The main flows lock the parent row first (for example the payment, then its linked record) and keep transactions short. PostgreSQL would
detect a deadlock and abort one transaction; the client would see a 500/409 and could retry with the same idempotency key safely.

## Transactions

**Q: What does `@Transactional` cover in a checkout?**
`RechargeService.initiate()` is one transaction: recharge row, payment row, coupon redemption and activity. An invalid coupon throws
and everything rolls back (`invalidCouponRollsBackTheWholeCheckout`). `CheckoutCouponService.applyToPayment()` is `MANDATORY` so it
can never run outside a checkout transaction.

**Q: Why evict the cache after commit?**
`PlanCatalogueCache.evictRechargePlansAfterCommit()` registers the eviction to run after the admin's transaction commits. Evicting
before the commit would let a concurrent reader load the old row and put it back in the cache.

## Security

**Q: 401 or 403?**
401 = we do not know who you are (no token, bad signature, expired, revoked). 403 = we know you but you lack the role or permission.
Accessing another customer's payment or ticket gives 404, so ids cannot be probed. Tests:
`enforcesAuthenticationRolesAndRefreshTokenRevocation`, `rejectsMissingExpiredTamperedTokensAndWrongRoles`.

**Q: How does logout work with stateless JWTs?**
Access tokens live 15 minutes. Logout records them in `access_token_revocation`, which `JwtTokenService.validateAccessToken()` checks
on every core-service request. Refresh tokens are stored hashed and rotated on each use; reuse of an old refresh token revokes every
session of that user. Known gap: notification-service only checks the signature.

**Q: Why not make notification-service check revocation too?**
The revocation list lives in core-service's own database. The options were: read core's table (two services sharing a database),
call core-service on every request (a new synchronous dependency: core down = notifications down), or add a Redis deny-list (a new
store and dependency). None was worth it for the risk, which is bounded: a revoked token works only on the notification endpoints
and for at most 15 minutes. The real fix is CO-0070: asymmetric signing (JWKS) plus an explicit revocation strategy such as very
short access tokens or a deny-list pushed to every service.

**Q: Brute force?**
Login: 5 failures lock the account for 15 minutes, counted under a row lock. OTP: 5 attempts per challenge. On top of that, when
rate limiting is on, `/api/v1/auth/**` allows 20 requests per minute per client IP (429 + `Retry-After` after that).

**Q: How does the rate limiter work, and why not in the gateway?**
`RateLimitFilter` (inside the security chain, after the JWT filter) picks a bucket: auth endpoints per IP, logged-in callers per
user id, other anonymous calls per IP. `RateLimiter` keeps a fixed-window counter in Redis: `SET key 0 EX ttl NX` then `INCR key`.
`INCR` is atomic, so several core-service instances share one exact count. It lives in core-service because the gateway has no
Redis client and adding one meant a new dependency. Tests: `RateLimitTests`, `RateLimiterTest`.

**Q: What if Redis is down?**
Configurable. Default fail-open: requests go through, because a limiter outage should not take the API down. `fail-open: false`
answers 503. Either way the limiter stops calling Redis for 10 seconds after an error, so requests do not each pay the timeout.

**Q: Weakness of a fixed window?**
A client can send the full limit at the end of one window and again at the start of the next: up to 2x in a short burst. A sliding
window log or token bucket fixes it (usually a small Lua script so the read and write stay atomic).

## Testing

**Q: Why Testcontainers instead of H2?**
The guarantees here depend on PostgreSQL behaviour: `FOR UPDATE`, `SKIP LOCKED`, `ON CONFLICT`, partial unique indexes, jsonb. H2
does not behave the same. `TestDatabaseConfiguration` starts one `postgres:17` container per test JVM, Flyway builds the real
schema, and `RedisCacheTests` starts a real `redis:7-alpine`. CI needs nothing but Docker.

**Q: How do you test concurrency?**
`PostgresConcurrencyAndConstraintTests` fires the same request from several threads released together by a latch, then asserts on
the database: one refund, one payment, one seat winner, coupon count at the limit.

**Q: How is Kafka tested?**
`OutboxTests` uses a mocked `KafkaTemplate` to simulate outages and half-failed batches; `KafkaRoundTripTests` uses embedded Kafka
for the real consumer, the dedup, the foreign-event filter and the dead-letter topic.

## Honest limits to mention

- Rate limiting is a basic fixed window in core-service only; notification-service ignores token revocation.
- Outbox order is per customer and by commit-visible id only; published outbox rows are never deleted.
- The one-success-per-recharge index is skipped on databases that already hold duplicates (and the training dataset drops it).
- Only support tickets use the `version` column for optimistic locking.
- The training backlog in `docs/tickets` contains deliberate bugs (see README section 10).
