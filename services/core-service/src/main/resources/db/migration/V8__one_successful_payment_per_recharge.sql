-- V8: the database itself guarantees ONE successful payment per recharge.
--
-- Why: PaymentService already prevents a second success (row lock on the payment + status-guarded UPDATE on the
-- recharge), but that only protects code paths that go through it. This partial unique index makes the rule hold for
-- every writer (admin reconciliation, scripts, a future "retry payment" flow).
--
-- Partial index: only rows with status = 'SUCCEEDED' take part, so a recharge may still have several FAILED / EXPIRED /
-- INITIATED attempts. Booking and subscription payments (recharge_id IS NULL) are not affected.
--
-- An existing database that ALREADY holds duplicate successful payments cannot get the index until they are cleaned
-- up (the synthetic training dataset has such rows on purpose, ticket CO-0015). Failing the migration there would stop
-- the application from starting, so in that case V8 only raises a WARNING and leaves the table unchanged; once the
-- duplicates are resolved, run the CREATE UNIQUE INDEX statement below by hand (CONCURRENTLY on a busy table).
DO $$
BEGIN
    IF EXISTS (
        SELECT recharge_id
        FROM payment_record
        WHERE status = 'SUCCEEDED' AND recharge_id IS NOT NULL
        GROUP BY recharge_id
        HAVING COUNT(*) > 1
    ) THEN
        RAISE WARNING 'V8: duplicate successful payments exist for some recharges; uq_payment_one_success_per_recharge was NOT created (see CO-0015)';
    ELSE
        CREATE UNIQUE INDEX uq_payment_one_success_per_recharge
            ON payment_record (recharge_id)
            WHERE status = 'SUCCEEDED' AND recharge_id IS NOT NULL;
    END IF;
END $$;
