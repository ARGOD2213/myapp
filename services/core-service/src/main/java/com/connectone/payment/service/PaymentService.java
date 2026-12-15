package com.connectone.payment.service;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.connectone.admin.service.CheckoutCouponService;
import com.connectone.common.exception.ApiException;
import com.connectone.common.metrics.BusinessMetrics;
import com.connectone.notification.service.NotificationService;
import com.connectone.payment.dto.PaymentDtos.ConfirmPaymentRequest;
import com.connectone.payment.dto.PaymentDtos.PaymentResponse;
import com.connectone.payment.dto.PaymentDtos.RefundRequest;
import com.connectone.payment.dto.PaymentDtos.RefundResponse;

@Service
public class PaymentService {

    private final JdbcTemplate jdbcTemplate;
    private final PaymentProvider paymentProvider;
    private final NotificationService notifications;
    private final CheckoutCouponService coupons;
    private final BusinessMetrics metrics;

    public PaymentService(
            JdbcTemplate jdbcTemplate,
            PaymentProvider paymentProvider,
            NotificationService notifications,
            CheckoutCouponService coupons,
            BusinessMetrics metrics) {
        this.jdbcTemplate = jdbcTemplate;
        this.coupons = coupons;
        this.metrics = metrics;
        this.paymentProvider = paymentProvider;
        this.notifications = notifications;
    }

    /** Columns every payment list/detail query returns; mapped by {@link #mapPaymentRow}. */
    private static final String PAYMENT_COLUMNS = "SELECT id, amount, currency, status, provider_reference, created_at ";

    @Transactional(readOnly = true)
    public List<PaymentResponse> history(long userId) {
        long customerId = customerId(userId);
        return jdbcTemplate.query(
                PAYMENT_COLUMNS + "FROM payment_record WHERE customer_id = ? ORDER BY created_at DESC, id DESC",
                this::mapPaymentRow,
                customerId);
    }

    /** Support/admin view of the newest 200 payments, optionally filtered by status. */
    @Transactional(readOnly = true)
    public List<PaymentResponse> monitor(String status) {
        if (status == null || status.isBlank()) {
            return jdbcTemplate.query(
                    PAYMENT_COLUMNS + "FROM payment_record ORDER BY created_at DESC, id DESC LIMIT 200",
                    this::mapPaymentRow);
        }
        return jdbcTemplate.query(
                PAYMENT_COLUMNS + "FROM payment_record WHERE status = ? ORDER BY created_at DESC, id DESC LIMIT 200",
                this::mapPaymentRow,
                status);
    }

    /**
     * Applies the payment provider's callback (SUCCEEDED or FAILED) to the payment and to the recharge, booking or
     * subscription it pays for. Everything below runs in ONE transaction: payment status, business status, coupon
     * release and the outbox notification event commit together or not at all.
     */
    @Transactional
    public PaymentResponse confirm(long userId, long paymentId, ConfirmPaymentRequest request) {
        // FOR UPDATE: duplicate callbacks for the same payment queue up here and run one at a time.
        Map<String, Object> payment = findPayment(paymentId, true);
        // Another customer's payment answers 404, not 403, so payment ids cannot be probed.
        if (((Number) payment.get("customer_id")).longValue() != customerId(userId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "Payment was not found");
        }
        // Idempotency: a callback id that was already applied returns the current state instead of applying twice.
        // payment_callback.callback_id is the primary key, so even a race cannot insert it twice.
        Map<String, Object> existingCallback = findCallback(request.callbackId());
        if (existingCallback != null) {
            if (((Number) existingCallback.get("payment_id")).longValue() != paymentId
                    || !request.outcome().equals(existingCallback.get("outcome"))) {
                throw new ApiException(HttpStatus.CONFLICT, "Callback identifier was already used");
            }
            return getPayment(paymentId);
        }
        if (!"INITIATED".equals(payment.get("status"))) {
            throw new ApiException(HttpStatus.CONFLICT, "Payment is not awaiting confirmation");
        }

        PaymentProvider.ProviderResult result =
                paymentProvider.confirm(request.outcome(), request.callbackId());
        jdbcTemplate.update(
                "INSERT INTO payment_callback (callback_id, payment_id, outcome) VALUES (?, ?, ?)",
                request.callbackId(), paymentId, result.outcome());
        String paymentStatus = "SUCCEEDED".equals(result.outcome()) ? "SUCCEEDED" : "FAILED";
        updatePaymentStatus(paymentId, paymentStatus, result.reference());
        updateLinkedBusinessStatus(payment, result.outcome());
        if (!succeeded(result.outcome())) {
            coupons.release(paymentId);
        }
        metrics.count("payment.confirmed", "outcome", result.outcome());
        notifyPaymentOutcome(payment, paymentId, succeeded(result.outcome()));
        return getPayment(paymentId);
    }

    /**
     * Moves an INITIATED payment to SUCCEEDED or FAILED.
     * The partial unique index uq_payment_one_success_per_recharge (V8) allows only one SUCCEEDED payment per recharge.
     * If a second payment of the same recharge tries to become SUCCEEDED, PostgreSQL rejects the UPDATE (when two
     * confirmations race, the second one waits for the first to commit and then fails). We turn that into a clear 409;
     * throwing rolls back this whole confirmation, so the callback row and the outbox event are not kept either.
     */
    private void updatePaymentStatus(long paymentId, String paymentStatus, String providerReference) {
        try {
            jdbcTemplate.update(
                    "UPDATE payment_record SET status = ?, provider_reference = ?, updated_at = CURRENT_TIMESTAMP "
                            + "WHERE id = ? AND status = 'INITIATED'",
                    paymentStatus, providerReference, paymentId);
        } catch (DuplicateKeyException exception) {
            throw new ApiException(HttpStatus.CONFLICT, "This recharge already has a successful payment");
        }
    }

    /**
     * Refunds part or all of a successful payment. Safe against double clicks (idempotency key) and against parallel
     * refunds of the same payment (row lock), so the refunded total can never exceed the paid amount.
     */
    @Transactional
    public RefundResponse refund(long userId, long paymentId, RefundRequest request) {
        // FOR UPDATE on the payment row: concurrent refunds of one payment run one after another, so the
        // "already refunded" sum below is always up to date when we compare it with the paid amount.
        Map<String, Object> payment = findPayment(paymentId, true);
        if (((Number) payment.get("customer_id")).longValue() != customerId(userId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "Payment was not found");
        }
        // Idempotency: the same key returns the refund created the first time (refund_record.idempotency_key is UNIQUE).
        Map<String, Object> existing = findRefund(request.idempotencyKey());
        if (existing != null) {
            if (((Number) existing.get("payment_id")).longValue() != paymentId
                    || ((BigDecimal) existing.get("amount")).compareTo(request.amount()) != 0) {
                throw new ApiException(HttpStatus.CONFLICT, "Idempotency key was already used for a different refund");
            }
            return toRefundResponse(existing);
        }
        if (!"SUCCEEDED".equals(payment.get("status"))) {
            throw new ApiException(HttpStatus.CONFLICT, "Only successful payments can be refunded");
        }
        BigDecimal refunded = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(amount), 0) FROM refund_record "
                        + "WHERE payment_id = ? AND status IN ('PENDING', 'SUCCEEDED')",
                BigDecimal.class,
                paymentId);
        BigDecimal totalRefund = refunded.add(request.amount());
        BigDecimal paidAmount = (BigDecimal) payment.get("amount");
        if (totalRefund.compareTo(paidAmount) > 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Refund amount exceeds the remaining payment balance");
        }

        long refundId = insertRefund(paymentId, request);
        // The simulated provider refunds instantly, so the refund moves straight from PENDING to SUCCEEDED.
        jdbcTemplate.update("UPDATE refund_record SET status = 'SUCCEEDED' WHERE id = ?", refundId);
        boolean fullyRefunded = totalRefund.compareTo(paidAmount) == 0;
        if (fullyRefunded) {
            markPaymentRefundedAndReverseLinkedRecord(payment, paymentId);
        }
        metrics.count("refund.created");
        notifications.enqueue(((Number) payment.get("customer_id")).longValue(), "REFUND_SUCCEEDED",
                "Refund processed", "A refund of " + request.amount() + " was processed.",
                "refund-" + request.idempotencyKey());
        return toRefundResponse(jdbcTemplate.queryForMap(
                "SELECT id, payment_id, amount, status, reason, created_at FROM refund_record WHERE id = ?", refundId));
    }

    private long insertRefund(long paymentId, RefundRequest request) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO refund_record (payment_id, amount, status, reason, idempotency_key) "
                            + "VALUES (?, ?, 'PENDING', ?, ?)",
                    new String[] {"id"});
            statement.setLong(1, paymentId);
            statement.setBigDecimal(2, request.amount());
            statement.setString(3, request.reason().strip());
            statement.setString(4, request.idempotencyKey());
            return statement;
        }, keyHolder);
        Number refundId = keyHolder.getKey();
        if (refundId == null) {
            throw new IllegalStateException("Database did not return the refund identifier");
        }
        return refundId.longValue();
    }

    /** After a FULL refund the payment becomes REFUNDED and the thing it paid for is undone. */
    private void markPaymentRefundedAndReverseLinkedRecord(Map<String, Object> payment, long paymentId) {
        jdbcTemplate.update(
                "UPDATE payment_record SET status = 'REFUNDED', updated_at = CURRENT_TIMESTAMP WHERE id = ?",
                paymentId);
        if (payment.get("recharge_id") != null) {
            jdbcTemplate.update(
                    "UPDATE recharge_transaction SET status = 'REVERSED', updated_at = CURRENT_TIMESTAMP "
                            + "WHERE id = ? AND status = 'SUCCEEDED'",
                    ((Number) payment.get("recharge_id")).longValue());
        }
        if (payment.get("subscription_id") != null) {
            long subscriptionId = ((Number) payment.get("subscription_id")).longValue();
            int cancelled = jdbcTemplate.update(
                    "UPDATE customer_subscription SET status = 'CANCELLED', auto_renew = FALSE, "
                            + "version = version + 1 WHERE id = ? "
                            + "AND status IN ('PENDING', 'ACTIVE', 'RENEWAL_FAILED')",
                    subscriptionId);
            if (cancelled == 1) {
                jdbcTemplate.update(
                        "INSERT INTO subscription_event (subscription_id, event_type, details) "
                                + "VALUES (?, 'REFUNDED', 'Subscription payment was fully refunded')",
                        subscriptionId);
            }
        }
        if (payment.get("booking_id") != null) {
            long bookingId = ((Number) payment.get("booking_id")).longValue();
            int cancelled = jdbcTemplate.update(
                    "UPDATE booking_record SET status = 'REFUNDED', updated_at = CURRENT_TIMESTAMP, "
                            + "version = version + 1 WHERE id = ? AND status = 'CONFIRMED'",
                    bookingId);
            if (cancelled != 1) {
                // Throwing rolls back the whole refund, including the refund row inserted above.
                throw new ApiException(HttpStatus.CONFLICT, "Booking is not in a refundable state");
            }
            jdbcTemplate.update("DELETE FROM booking_seat_claim WHERE booking_id = ?", bookingId);
        }
    }

    /**
     * Moves the recharge, subscription or booking that this payment pays for to its next state. Every UPDATE is
     * guarded by the expected current status (e.g. WHERE status = 'PENDING'): if the record is no longer in that
     * state, 0 rows change and we throw 409, which rolls back the whole confirmation.
     */
    private void updateLinkedBusinessStatus(Map<String, Object> payment, String outcome) {
        boolean succeeded = succeeded(outcome);
        if (payment.get("recharge_id") != null) {
            updateRecharge(((Number) payment.get("recharge_id")).longValue(), succeeded);
        }
        if (payment.get("subscription_id") != null) {
            updateSubscription(((Number) payment.get("subscription_id")).longValue(), succeeded);
        }
        if (payment.get("booking_id") != null) {
            updateBooking(((Number) payment.get("booking_id")).longValue(), succeeded);
        }
    }

    /** Paid recharge: SUCCEEDED with an expiry date from the plan's validity. Failed payment: FAILED. */
    private void updateRecharge(long rechargeId, boolean succeeded) {
        if (succeeded) {
            Integer validityDays = jdbcTemplate.queryForObject(
                    "SELECT p.validity_days FROM recharge_transaction r "
                            + "JOIN recharge_plan p ON p.id = r.plan_id WHERE r.id = ?",
                    Integer.class, rechargeId);
            int updated = jdbcTemplate.update(
                    "UPDATE recharge_transaction SET status = 'SUCCEEDED', "
                            + "expires_at = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ? AND status = 'PENDING'",
                    Timestamp.valueOf(LocalDateTime.now().plusDays(validityDays)),
                    rechargeId);
            if (updated != 1) {
                throw new ApiException(HttpStatus.CONFLICT, "Recharge is not awaiting payment confirmation");
            }
        } else {
            int updated = jdbcTemplate.update(
                    "UPDATE recharge_transaction SET status = 'FAILED', updated_at = CURRENT_TIMESTAMP "
                            + "WHERE id = ? AND status = 'PENDING'",
                    rechargeId);
            if (updated != 1) {
                throw new ApiException(HttpStatus.CONFLICT, "Recharge is not awaiting payment confirmation");
            }
        }
    }

    /** Paid subscription: ACTIVE and extended by one billing period. Failed payment: RENEWAL_FAILED. */
    private void updateSubscription(long subscriptionId, boolean succeeded) {
        if (succeeded) {
            Integer days = jdbcTemplate.queryForObject(
                    "SELECT p.billing_period_days FROM customer_subscription s "
                            + "JOIN subscription_plan p ON p.id = s.plan_id WHERE s.id = ?",
                    Integer.class, subscriptionId);
            Map<String, Object> subscription = jdbcTemplate.queryForMap(
                    "SELECT status, expires_at FROM customer_subscription WHERE id = ? FOR UPDATE", subscriptionId);
            LocalDateTime now = LocalDateTime.now();
            LocalDateTime expiration = ((Timestamp) subscription.get("expires_at")).toLocalDateTime();
            // A new or lapsed subscription starts counting from today; an early renewal extends the current end date.
            LocalDateTime newExpiration;
            if ("PENDING".equals(subscription.get("status")) || !expiration.isAfter(now)) {
                newExpiration = now.plusDays(days);
            } else {
                newExpiration = expiration.plusDays(days);
            }
            int updated = jdbcTemplate.update(
                    "UPDATE customer_subscription SET "
                            + "starts_at = CASE WHEN status = 'PENDING' THEN ? ELSE starts_at END, "
                            + "expires_at = ?, status = 'ACTIVE', version = version + 1 "
                            + "WHERE id = ? AND status IN ('PENDING', 'ACTIVE', 'RENEWAL_FAILED')",
                    Timestamp.valueOf(now),
                    Timestamp.valueOf(newExpiration),
                    subscriptionId);
            if (updated != 1) {
                throw new ApiException(HttpStatus.CONFLICT, "Subscription is not awaiting payment confirmation");
            }
        } else {
            int updated = jdbcTemplate.update(
                    "UPDATE customer_subscription SET status = 'RENEWAL_FAILED', version = version + 1 "
                            + "WHERE id = ? AND status IN ('PENDING', 'ACTIVE')",
                    subscriptionId);
            if (updated != 1) {
                throw new ApiException(HttpStatus.CONFLICT, "Subscription is not awaiting payment confirmation");
            }
        }
    }

    /** Paid booking: CONFIRMED. Failed payment: CANCELLED and the seat is released for other customers. */
    private void updateBooking(long bookingId, boolean succeeded) {
        if (succeeded) {
            int updated = jdbcTemplate.update(
                    "UPDATE booking_record SET status = 'CONFIRMED', updated_at = CURRENT_TIMESTAMP, "
                            + "version = version + 1 WHERE id = ? AND status = 'PENDING'",
                    bookingId);
            if (updated != 1) {
                throw new ApiException(HttpStatus.CONFLICT, "Booking is not awaiting payment confirmation");
            }
        } else {
            int updated = jdbcTemplate.update(
                    "UPDATE booking_record SET status = 'CANCELLED', updated_at = CURRENT_TIMESTAMP, "
                            + "version = version + 1 WHERE id = ? AND status = 'PENDING'",
                    bookingId);
            if (updated != 1) {
                throw new ApiException(HttpStatus.CONFLICT, "Booking is not awaiting payment confirmation");
            }
            jdbcTemplate.update("DELETE FROM booking_seat_claim WHERE booking_id = ?", bookingId);
        }
    }

    /**
     * Writes the customer notifications for this payment outcome into the outbox (same transaction). Each event has a
     * deterministic idempotency key such as payment-42-SUCCEEDED, so a re-sent Kafka message is stored only once
     * by notification-service.
     */
    private void notifyPaymentOutcome(Map<String, Object> payment, long paymentId, boolean succeeded) {
        long customerId = ((Number) payment.get("customer_id")).longValue();
        String outcome = succeeded ? "SUCCEEDED" : "FAILED";
        notifications.enqueue(customerId, succeeded ? "PAYMENT_SUCCEEDED" : "PAYMENT_FAILED",
                succeeded ? "Payment successful" : "Payment failed",
                "Payment " + paymentId + " " + outcome.toLowerCase(Locale.ROOT) + ".",
                "payment-" + paymentId + "-" + outcome);
        if (payment.get("booking_id") != null) {
            notifications.enqueue(customerId, succeeded ? "BOOKING_CONFIRMED" : "BOOKING_PAYMENT_FAILED",
                    succeeded ? "Booking confirmed" : "Booking payment failed",
                    succeeded ? "Your booking is confirmed." : "Your booking could not be completed.",
                    "booking-payment-" + payment.get("booking_id") + "-" + outcome);
        }
        if (payment.get("recharge_id") != null) {
            notifications.enqueue(customerId, succeeded ? "RECHARGE_SUCCEEDED" : "RECHARGE_FAILED",
                    succeeded ? "Recharge successful" : "Recharge failed",
                    "Your recharge " + outcome.toLowerCase(Locale.ROOT) + ".",
                    "recharge-payment-" + paymentId + "-" + outcome);
        }
        if (payment.get("subscription_id") != null) {
            notifications.enqueue(customerId, succeeded ? "SUBSCRIPTION_ACTIVE" : "SUBSCRIPTION_RENEWAL_FAILED",
                    succeeded ? "Subscription active" : "Subscription payment failed",
                    "Your subscription payment " + outcome.toLowerCase(Locale.ROOT) + ".",
                    "subscription-payment-" + paymentId + "-" + outcome);
        }
    }

    private boolean succeeded(String outcome) {
        return "SUCCEEDED".equals(outcome);
    }

    private Map<String, Object> findPayment(long paymentId, boolean lock) {
        String sql = "SELECT id, customer_id, recharge_id, booking_id, subscription_id, amount, currency, "
                + "status, provider_reference, created_at FROM payment_record WHERE id = ?"
                + (lock ? " FOR UPDATE" : "");
        try {
            return jdbcTemplate.queryForMap(sql, paymentId);
        } catch (EmptyResultDataAccessException exception) {
            throw new ApiException(HttpStatus.NOT_FOUND, "Payment was not found");
        }
    }

    private Map<String, Object> findCallback(String callbackId) {
        try {
            return jdbcTemplate.queryForMap(
                    "SELECT callback_id, payment_id, outcome FROM payment_callback WHERE callback_id = ?",
                    callbackId);
        } catch (EmptyResultDataAccessException exception) {
            return null;
        }
    }

    private Map<String, Object> findRefund(String idempotencyKey) {
        try {
            return jdbcTemplate.queryForMap(
                    "SELECT id, payment_id, amount, status, reason, created_at FROM refund_record "
                            + "WHERE idempotency_key = ?",
                    idempotencyKey);
        } catch (EmptyResultDataAccessException exception) {
            return null;
        }
    }

    private PaymentResponse getPayment(long paymentId) {
        return jdbcTemplate.queryForObject(PAYMENT_COLUMNS + "FROM payment_record WHERE id = ?", this::mapPaymentRow, paymentId);
    }

    private PaymentResponse mapPaymentRow(ResultSet result, int rowNumber) throws SQLException {
        return toPaymentResponse(
                result.getLong("id"),
                result.getBigDecimal("amount"),
                result.getString("currency"),
                result.getString("status"),
                result.getString("provider_reference"),
                result.getTimestamp("created_at"));
    }

    private long customerId(long userId) {
        try {
            return jdbcTemplate.queryForObject(
                    "SELECT id FROM customer_profile WHERE user_id = ?", Long.class, userId);
        } catch (EmptyResultDataAccessException exception) {
            throw new ApiException(HttpStatus.NOT_FOUND, "Customer profile was not found");
        }
    }

    private PaymentResponse toPaymentResponse(
            long id,
            BigDecimal amount,
            String currency,
            String status,
            String providerReference,
            Timestamp createdAt) {
        return new PaymentResponse(
                id, amount, currency, status, providerReference, toLocalDateTime(createdAt));
    }

    private RefundResponse toRefundResponse(Map<String, Object> refund) {
        return new RefundResponse(
                ((Number) refund.get("id")).longValue(),
                ((Number) refund.get("payment_id")).longValue(),
                (BigDecimal) refund.get("amount"),
                (String) refund.get("status"),
                (String) refund.get("reason"),
                toLocalDateTime((Timestamp) refund.get("created_at")));
    }

    private LocalDateTime toLocalDateTime(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toLocalDateTime();
    }
}
