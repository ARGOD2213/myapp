package com.connectone.customer.service;

import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.connectone.common.database.JdbcRowSupport;
import com.connectone.common.exception.ApiException;

/** Customer self-service actions: edit own profile, choose the primary number, disconnect a number, list own refunds. */
@Service
public class CustomerSelfService {

    private final JdbcTemplate jdbcTemplate;

    public CustomerSelfService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional
    public void updateProfile(long userId, String firstName, String lastName, String displayLanguage) {
        int updated = jdbcTemplate.update(
                "UPDATE customer_profile SET first_name = ?, last_name = ?, display_language = ?, updated_at = CURRENT_TIMESTAMP "
                        + "WHERE user_id = ? AND account_status = 'ACTIVE'",
                firstName.strip(), lastName.strip(), displayLanguage, userId);
        if (updated != 1) {
            throw new ApiException(HttpStatus.FORBIDDEN, "Customer account is not active");
        }
    }

    @Transactional
    public void makePrimary(long userId, long mobileNumberId) {
        long customerId = customerId(userId);
        // Lock all of the customer's numbers: two parallel "make primary" calls cannot both clear and set the flag.
        // The partial unique index uq_mobile_primary_per_customer is the last line of defence (one primary per customer).
        jdbcTemplate.queryForList("SELECT id FROM mobile_number WHERE customer_id = ? FOR UPDATE", customerId);
        Integer eligible = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM mobile_number WHERE id = ? AND customer_id = ? AND status = 'ACTIVE'",
                Integer.class, mobileNumberId, customerId);
        if (eligible == null || eligible == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "Active mobile number was not found");
        }
        jdbcTemplate.update("UPDATE mobile_number SET is_primary = FALSE WHERE customer_id = ? AND is_primary", customerId);
        jdbcTemplate.update("UPDATE mobile_number SET is_primary = TRUE WHERE id = ?", mobileNumberId);
    }

    @Transactional
    public void disconnect(long userId, long mobileNumberId) {
        long customerId = customerId(userId);
        // Ownership first (another customer's number is 404, and reveals nothing about its recharges), then lock the
        // row: RechargeService.initiate locks the same row, so a recharge cannot start between our check and update.
        List<String> statuses = jdbcTemplate.queryForList(
                "SELECT status FROM mobile_number WHERE id = ? AND customer_id = ? FOR UPDATE",
                String.class, mobileNumberId, customerId);
        if (statuses.isEmpty() || "DISCONNECTED".equals(statuses.get(0))) {
            throw new ApiException(HttpStatus.NOT_FOUND, "Mobile number was not found");
        }
        Integer pending = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM recharge_transaction WHERE mobile_number_id = ? AND status IN ('PENDING', 'PROCESSING')",
                Integer.class, mobileNumberId);
        if (pending != null && pending > 0) {
            throw new ApiException(HttpStatus.CONFLICT, "The number has a recharge in progress");
        }
        jdbcTemplate.update(
                "UPDATE mobile_number SET status = 'DISCONNECTED', is_primary = FALSE WHERE id = ?", mobileNumberId);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> myRefunds(long userId) {
        return JdbcRowSupport.camelCaseRows(jdbcTemplate.queryForList(
                "SELECT r.id, r.payment_id, r.amount, p.amount AS payment_amount, r.status, r.reason, r.created_at "
                        + "FROM refund_record r JOIN payment_record p ON p.id = r.payment_id "
                        + "WHERE p.customer_id = ? ORDER BY r.created_at DESC, r.id DESC LIMIT 200",
                customerId(userId)));
    }

    @Transactional(readOnly = true)
    public long customerId(long userId) {
        List<Long> ids = jdbcTemplate.queryForList("SELECT id FROM customer_profile WHERE user_id = ?", Long.class, userId);
        if (ids.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "Customer profile was not found");
        }
        return ids.get(0);
    }
}
