package com.connectone.common.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import com.connectone.TestDatabaseConfiguration;
import com.connectone.notification.service.NotificationService;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Outbox guarantees on PostgreSQL: transactional write, at-least-once relay, Kafka outage tolerance. */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestDatabaseConfiguration.class)
class OutboxTests {

    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired NotificationService notifications;
    @Autowired OutboxService outbox;

    private long customer() {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        long user = jdbc.queryForObject("INSERT INTO app_user (email, password_hash) VALUES (?, 'x') RETURNING id", Long.class, "ob-" + tag + "@t.test");
        return jdbc.queryForObject("INSERT INTO customer_profile (user_id, first_name, last_name) VALUES (?, 'O', 'B') RETURNING id", Long.class, user);
    }

    private OutboxRelay relay(KafkaTemplate<String, String> kafka) {
        return new OutboxRelay(jdbc, tx, kafka, new SimpleMeterRegistry(), "test.topic", 100);
    }

    @SuppressWarnings("unchecked")
    private KafkaTemplate<String, String> kafkaThatAcknowledges() {
        KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        when(kafka.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));
        return kafka;
    }

    @Test
    void eventIsWrittenInTheCallersTransactionAndRolledBackWithIt() {
        long customerId = customer();
        String key = "tx-" + UUID.randomUUID();

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            notifications.enqueue(customerId, "TEST_EVENT", "s", "m", key);
            throw new IllegalStateException("business step failed after the event was recorded");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE payload->>'idempotencyKey' = ?", Integer.class, key)).isZero();

        tx.executeWithoutResult(status -> notifications.enqueue(customerId, "TEST_EVENT", "s", "m", key));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE payload->>'idempotencyKey' = ?", Integer.class, key)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT payload->>'customerId' FROM outbox_event WHERE payload->>'idempotencyKey' = ?", String.class, key))
                .isEqualTo(Long.toString(customerId));
    }

    @Test
    void relayPublishesInOrderWithTheCustomerAsKeyAndMarksRowsPublished() {
        long customerId = customer();
        String key = "relay-" + UUID.randomUUID();
        tx.executeWithoutResult(status -> notifications.enqueue(customerId, "RELAY_TEST", "s", "m", key));
        KafkaTemplate<String, String> kafka = kafkaThatAcknowledges();

        relay(kafka).relay();

        org.mockito.ArgumentCaptor<ProducerRecord<String, String>> sent = org.mockito.ArgumentCaptor.forClass(ProducerRecord.class);
        org.mockito.Mockito.verify(kafka, org.mockito.Mockito.atLeastOnce()).send(sent.capture());
        ProducerRecord<String, String> record = sent.getAllValues().stream().filter(r -> r.value().contains(key)).findFirst().orElseThrow();
        assertThat(record.topic()).isEqualTo("test.topic");
        assertThat(record.key()).isEqualTo(Long.toString(customerId));
        assertThat(new String(record.headers().lastHeader("event-type").value())).isEqualTo("notification.requested");
        assertThat(jdbc.queryForObject("SELECT published_at IS NOT NULL FROM outbox_event WHERE payload->>'idempotencyKey' = ?", Boolean.class, key)).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void kafkaOutageLeavesRowsUnpublishedAndTheyAreSentAfterRecovery() {
        long customerId = customer();
        String key = "outage-" + UUID.randomUUID();
        tx.executeWithoutResult(status -> notifications.enqueue(customerId, "OUTAGE_TEST", "s", "m", key));
        KafkaTemplate<String, String> down = mock(KafkaTemplate.class);
        when(down.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker unavailable")));

        relay(down).relay();   // must not throw: the API must not depend on Kafka being up
        assertThat(jdbc.queryForObject("SELECT published_at IS NULL FROM outbox_event WHERE payload->>'idempotencyKey' = ?", Boolean.class, key)).isTrue();

        relay(kafkaThatAcknowledges()).relay();   // broker is back
        assertThat(jdbc.queryForObject("SELECT published_at IS NOT NULL FROM outbox_event WHERE payload->>'idempotencyKey' = ?", Boolean.class, key)).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void failureInTheMiddleOfABatchResendsTheWholeBatchAtLeastOnce() {
        long customerId = customer();
        String firstKey = "batch-1-" + UUID.randomUUID();
        String secondKey = "batch-2-" + UUID.randomUUID();
        tx.executeWithoutResult(status -> {
            notifications.enqueue(customerId, "BATCH_TEST", "s", "m", firstKey);
            notifications.enqueue(customerId, "BATCH_TEST", "s", "m", secondKey);
        });
        // Kafka acknowledges every record except the one carrying secondKey.
        KafkaTemplate<String, String> flaky = mock(KafkaTemplate.class);
        when(flaky.send(any(ProducerRecord.class))).thenAnswer(invocation -> {
            ProducerRecord<String, String> record = invocation.getArgument(0);
            if (record.value().contains(secondKey)) {
                return CompletableFuture.failedFuture(new IllegalStateException("broker timeout"));
            }
            return CompletableFuture.completedFuture(mock(SendResult.class));
        });

        relay(flaky).relay();

        // The batch transaction rolled back, so the first row is NOT marked published although Kafka already has it:
        // it will be sent again (a duplicate), which the consumer's unique key turns into a no-op.
        String unpublished = "SELECT published_at IS NULL FROM outbox_event WHERE payload->>'idempotencyKey' = ?";
        assertThat(jdbc.queryForObject(unpublished, Boolean.class, firstKey)).isTrue();
        assertThat(jdbc.queryForObject(unpublished, Boolean.class, secondKey)).isTrue();

        relay(kafkaThatAcknowledges()).relay();
        assertThat(jdbc.queryForObject(unpublished, Boolean.class, firstKey)).isFalse();
        assertThat(jdbc.queryForObject(unpublished, Boolean.class, secondKey)).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void twoRelaysRunningAtTheSameTimeSendEachRowOnceAndKeepPerAggregateOrder() throws Exception {
        // Start from an empty backlog so only this test's rows are in play (test classes run one after another).
        jdbc.update("UPDATE outbox_event SET published_at = CURRENT_TIMESTAMP WHERE published_at IS NULL");
        String run = UUID.randomUUID().toString().substring(0, 8);
        int aggregates = 8;
        int eventsPerAggregate = 6;
        // Blocks of 6 events per aggregate with a batch size of 5: the two relays' batches overlap on the same aggregate.
        for (int aggregate = 0; aggregate < aggregates; aggregate++) {
            for (int sequence = 0; sequence < eventsPerAggregate; sequence++) {
                String aggregateId = "order-" + run + "-" + aggregate;
                Map<String, Object> payload = Map.of("run", run, "aggregate", aggregateId, "sequence", sequence);
                tx.executeWithoutResult(status -> outbox.publish("test", aggregateId, "order.test", payload));
            }
        }

        // Kafka stand-in: records every send in arrival order. The FIRST send of each relay waits until the other relay
        // also reaches its first send, so both relays are guaranteed to hold locked batches at the same moment.
        List<String> sentValues = Collections.synchronizedList(new ArrayList<>());
        Set<String> threadsThatSent = ConcurrentHashMap.newKeySet();
        CyclicBarrier bothRelaysBusy = new CyclicBarrier(2);
        KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        when(kafka.send(any(ProducerRecord.class))).thenAnswer(invocation -> {
            ProducerRecord<String, String> record = invocation.getArgument(0);
            if (threadsThatSent.add(Thread.currentThread().getName())) {
                try {
                    bothRelaysBusy.await(10, TimeUnit.SECONDS);
                } catch (TimeoutException | BrokenBarrierException e) {
                    // the other relay never sent anything; the assertion on threadsThatSent below reports it
                }
            }
            sentValues.add(record.value());
            Thread.sleep(2);
            return CompletableFuture.completedFuture(mock(SendResult.class));
        });
        OutboxRelay relayA = new OutboxRelay(jdbc, tx, kafka, new SimpleMeterRegistry(), "test.topic", 5);
        OutboxRelay relayB = new OutboxRelay(jdbc, tx, kafka, new SimpleMeterRegistry(), "test.topic", 5);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        Future<?> a = pool.submit(() -> runUntilNothingIsLeft(relayA, run));
        Future<?> b = pool.submit(() -> runUntilNothingIsLeft(relayB, run));
        a.get(60, TimeUnit.SECONDS);
        b.get(60, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertThat(threadsThatSent).hasSize(2);   // both relays really published
        // 1. no row was sent twice: 48 rows, 48 distinct sends
        List<String> ourSends = new ArrayList<>();
        for (String value : sentValues) {
            if (value.contains(run)) {
                ourSends.add(value);
            }
        }
        assertThat(ourSends).hasSize(aggregates * eventsPerAggregate).doesNotHaveDuplicates();
        // 2. per aggregate, events reached Kafka in the order they were written (sequence 0, 1, 2, ...)
        Map<String, Integer> nextExpectedSequence = new HashMap<>();
        for (String value : ourSends) {
            JsonNode event = new ObjectMapper().readTree(value);
            String aggregateId = event.get("aggregate").asText();
            int expected = nextExpectedSequence.getOrDefault(aggregateId, 0);
            assertThat(event.get("sequence").asInt()).as("order of %s", aggregateId).isEqualTo(expected);
            nextExpectedSequence.put(aggregateId, expected + 1);
        }
    }

    @Test
    void relaySkipsAnAggregateWhoseOlderEventIsHeldByAnotherRelay() throws Exception {
        jdbc.update("UPDATE outbox_event SET published_at = CURRENT_TIMESTAMP WHERE published_at IS NULL");
        String run = UUID.randomUUID().toString().substring(0, 8);
        String customerX = "x-" + run;
        String customerY = "y-" + run;
        tx.executeWithoutResult(status -> {
            outbox.publish("test", customerX, "order.test", Map.of("run", run, "name", "x0"));
            outbox.publish("test", customerX, "order.test", Map.of("run", run, "name", "x1"));
            outbox.publish("test", customerY, "order.test", Map.of("run", run, "name", "y0"));
        });
        long x0 = jdbc.queryForObject("SELECT id FROM outbox_event WHERE payload->>'name' = 'x0' AND payload->>'run' = ?", Long.class, run);

        // "Another relay" = a transaction on another thread that has locked x0 and has not committed yet.
        CountDownLatch x0Locked = new CountDownLatch(1);
        CountDownLatch releaseX0 = new CountDownLatch(1);
        ExecutorService otherThread = Executors.newSingleThreadExecutor();
        Future<?> otherRelay = otherThread.submit(() -> tx.executeWithoutResult(status -> {
            jdbc.queryForList("SELECT id FROM outbox_event WHERE id = ? FOR UPDATE", x0);
            x0Locked.countDown();
            try {
                releaseX0.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        assertThat(x0Locked.await(10, TimeUnit.SECONDS)).isTrue();

        List<String> sent = Collections.synchronizedList(new ArrayList<>());
        KafkaTemplate<String, String> kafka = kafkaThatRecords(sent);
        relay(kafka).relay();
        // x1 must NOT overtake x0 (still held by the other relay); y0 belongs to another aggregate and goes out.
        assertThat(namesOf(sent, run)).containsExactly("y0");

        releaseX0.countDown();   // the other relay ends without sending (as if its batch had failed)
        otherRelay.get(30, TimeUnit.SECONDS);
        otherThread.shutdownNow();
        relay(kafka).relay();
        assertThat(namesOf(sent, run)).containsExactly("y0", "x0", "x1");
    }

    @SuppressWarnings("unchecked")
    private KafkaTemplate<String, String> kafkaThatRecords(List<String> sent) {
        KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        when(kafka.send(any(ProducerRecord.class))).thenAnswer(invocation -> {
            ProducerRecord<String, String> record = invocation.getArgument(0);
            sent.add(record.value());
            return CompletableFuture.completedFuture(mock(SendResult.class));
        });
        return kafka;
    }

    private static List<String> namesOf(List<String> sentValues, String run) throws Exception {
        List<String> names = new ArrayList<>();
        for (String value : sentValues) {
            JsonNode event = new ObjectMapper().readTree(value);
            if (run.equals(event.path("run").asText())) {
                names.add(event.path("name").asText());
            }
        }
        return names;
    }

    private void runUntilNothingIsLeft(OutboxRelay relay, String run) {
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            relay.relay();
            Integer left = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM outbox_event WHERE published_at IS NULL AND payload->>'run' = ?", Integer.class, run);
            if (left == 0) {
                return;
            }
        }
    }
}
