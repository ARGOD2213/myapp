package com.connectone.common.outbox;

import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Publishes unpublished outbox rows to Kafka, oldest first, with key = aggregate id (the customer id), so all events
 * of one customer go to the same partition. Delivery is AT-LEAST-ONCE: if the process dies after Kafka acknowledged a
 * message but before the row is marked published, the row is sent again; consumers must be idempotent (notification-
 * service is). If Kafka is down the rows simply accumulate; the API keeps working.
 *
 * Several core-service instances (several relays) at the same time:
 * <ul>
 * <li>No double sending: each relay claims its rows with {@code SELECT ... FOR UPDATE SKIP LOCKED}. A row locked by one
 * relay is invisible to the others' claim until that relay commits, and after the commit it is already published.</li>
 * <li>Per-aggregate order: SKIP LOCKED alone could let relay B send customer 7's event #150 while relay A is still
 * sending customer 7's event #5. So before sending, a relay checks whether an OLDER unpublished event of the same
 * aggregate exists outside its own batch (= held by another relay). If so it skips that aggregate in this run and leaves
 * the rows for the next run. Rows are sent one by one and each send waits for Kafka's acknowledgement, so the older event
 * is in Kafka before the newer one can be sent.</li>
 * </ul>
 * What is NOT guaranteed: order across different aggregates, and order between two transactions of the same aggregate
 * that commit in the opposite order of their ids (a row only becomes visible when its transaction commits). After a batch
 * fails half-way, the rows Kafka already had are sent again, so a consumer can see 5, 6, 5, 6: the first copies are in
 * order and the repeats must be ignored (notification-service ignores them by idempotency key).
 */
@Component
@ConditionalOnProperty(name = "connectone.outbox.relay.enabled", havingValue = "true", matchIfMissing = true)
public class OutboxRelay {

    private static final Logger LOGGER = LoggerFactory.getLogger(OutboxRelay.class);

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate tx;
    private final KafkaTemplate<String, String> kafka;
    private final String topic;
    private final int batchSize;
    private final AtomicLong pending = new AtomicLong();
    private volatile boolean degraded;

    public OutboxRelay(JdbcTemplate jdbcTemplate, TransactionTemplate tx, KafkaTemplate<String, String> kafka,
            MeterRegistry meters, @Value("${connectone.events.topic:connectone.events.v1}") String topic,
            @Value("${connectone.outbox.relay.batch-size:100}") int batchSize) {
        this.jdbcTemplate = jdbcTemplate;
        this.tx = tx;
        this.kafka = kafka;
        this.topic = topic;
        this.batchSize = batchSize;
        meters.gauge("connectone.outbox.pending", pending);
    }

    @Scheduled(fixedDelayString = "${connectone.outbox.relay.interval-ms:500}")
    public void relay() {
        try {
            Integer sent = tx.execute(status -> publishBatch());
            degraded = false;
            if (sent != null && sent > 0) {
                LOGGER.info("event=outbox_published count={}", sent);
            }
        } catch (RuntimeException e) {
            if (!degraded) { // log the transition once, not every 500 ms
                LOGGER.warn("event=outbox_relay_degraded cause={} (rows stay in the outbox and are retried)", e.getClass().getSimpleName());
            }
            degraded = true;
        }
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE published_at IS NULL", Long.class);
        pending.set(count == null ? 0 : count);
    }

    /** Runs inside one transaction (see relay()); the row locks from the claim are held until it commits. */
    int publishBatch() {
        List<Map<String, Object>> rows = claimOldestUnpublishedRows();
        Map<String, Long> oldestRowHeldElsewhere = oldestUnpublishedRowOutsideBatch(rows);
        Set<String> blockedAggregates = new HashSet<>();
        int sent = 0;
        for (Map<String, Object> row : rows) {
            long id = ((Number) row.get("id")).longValue();
            String aggregateId = (String) row.get("aggregate_id");
            Long olderRowElsewhere = oldestRowHeldElsewhere.get(aggregateId);
            if (blockedAggregates.contains(aggregateId) || (olderRowElsewhere != null && olderRowElsewhere < id)) {
                // Another relay still owns an older event of this aggregate: sending this one now could overtake it.
                // Skip the aggregate for this run (later rows of it too); the next run picks the rows up again.
                blockedAggregates.add(aggregateId);
                continue;
            }
            sendAndWaitForAck(row);
            jdbcTemplate.update("UPDATE outbox_event SET published_at = CURRENT_TIMESTAMP WHERE id = ?", id);
            sent++;
        }
        return sent;
    }

    /**
     * Oldest unpublished rows first. FOR UPDATE locks them for this transaction; SKIP LOCKED makes another relay jump
     * over rows that are already locked instead of waiting for them, so two relays never claim the same row.
     */
    private List<Map<String, Object>> claimOldestUnpublishedRows() {
        return jdbcTemplate.queryForList(
                "SELECT id, aggregate_id, event_type, payload::text AS payload, correlation_id FROM outbox_event "
                        + "WHERE published_at IS NULL ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED",
                batchSize);
    }

    /**
     * For the aggregates in this batch: the smallest id of an unpublished row that is NOT in this batch. Because the
     * claim takes the oldest rows that are not locked, an older unpublished row outside the batch is one that another
     * relay has locked (or one that has just been released after that relay's batch failed).
     */
    private Map<String, Long> oldestUnpublishedRowOutsideBatch(List<Map<String, Object>> rows) {
        Map<String, Long> oldestByAggregate = new HashMap<>();
        if (rows.isEmpty()) {
            return oldestByAggregate;
        }
        Set<String> aggregateIds = new HashSet<>();
        List<Long> batchIds = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            aggregateIds.add((String) row.get("aggregate_id"));
            batchIds.add(((Number) row.get("id")).longValue());
        }
        jdbcTemplate.query(
                "SELECT aggregate_id, MIN(id) AS oldest_id FROM outbox_event "
                        + "WHERE published_at IS NULL AND aggregate_id = ANY(?) AND NOT (id = ANY(?)) "
                        + "GROUP BY aggregate_id",
                statement -> {
                    Connection connection = statement.getConnection();
                    Array aggregates = connection.createArrayOf("varchar", aggregateIds.toArray());
                    Array ids = connection.createArrayOf("bigint", batchIds.toArray());
                    statement.setArray(1, aggregates);
                    statement.setArray(2, ids);
                },
                resultSet -> {
                    oldestByAggregate.put(resultSet.getString("aggregate_id"), resultSet.getLong("oldest_id"));
                });
        return oldestByAggregate;
    }

    private void sendAndWaitForAck(Map<String, Object> row) {
        ProducerRecord<String, String> record = new ProducerRecord<>(topic, (String) row.get("aggregate_id"), (String) row.get("payload"));
        record.headers().add("event-type", ((String) row.get("event_type")).getBytes(StandardCharsets.UTF_8));
        if (row.get("correlation_id") != null) {
            record.headers().add("correlation-id", ((String) row.get("correlation_id")).getBytes(StandardCharsets.UTF_8));
        }
        try {
            kafka.send(record).get(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (Exception e) {
            throw new IllegalStateException("Kafka publish failed", e); // rolls back: earlier rows of this batch are re-sent (at-least-once)
        }
    }
}
