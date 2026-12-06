package kz.insar.blogplatform.async;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Moves the outbox to Kafka: in one transaction take up to 500 oldest rows (FOR UPDATE SKIP LOCKED, so relays in
 * several pods take different rows instead of waiting for each other), send them, wait for the acknowledgements,
 * delete them, commit. If Kafka fails, the transaction rolls back and the rows stay for the next attempt
 * (backoff up to 5 s). If the commit fails after a successful send, the rows are sent again: at least once, the
 * consumer is idempotent.
 * <p>
 * Also deletes processed_events older than 7 days (longer than any redelivery can come late).
 */
@Slf4j
public class OutboxRelay implements SmartLifecycle {

    private static final int BATCH = 500;

    record Row(long id, String topic, String key, String payload) {
    }

    private final JdbcClient jdbc;

    private final TransactionTemplate transaction;

    private final Producer<String, String> producer;

    private final AtomicLong backlog = new AtomicLong();

    private final Counter relayed;

    private volatile boolean running;

    private Thread worker;

    public OutboxRelay(JdbcClient jdbc, TransactionTemplate transaction, Producer<String, String> producer,
                       MeterRegistry registry) {
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.producer = producer;
        this.relayed = Counter.builder("blog.outbox.relayed").register(registry);
        Gauge.builder("blog.outbox.backlog", backlog, AtomicLong::get)
                .description("rows in the outbox not yet sent to Kafka").register(registry);
    }

    @Override
    public void start() {
        running = true;
        worker = Thread.ofPlatform().name("outbox-relay").start(this::run);
    }

    private void run() {
        long backoff = 100;
        long nextHousekeeping = 0;
        while (running) {
            try {
                if (System.currentTimeMillis() >= nextHousekeeping) {
                    housekeeping();
                    nextHousekeeping = System.currentTimeMillis() + 5_000;
                }
                int sent = relayBatch();
                relayed.increment(sent);
                backoff = 100;
                if (sent < BATCH) {
                    sleep(50);        // outbox drained: poll again soon, the delay of a comment count is ~50 ms
                }
            } catch (RuntimeException e) {
                log.warn("outbox relay failed ({}), retry in {} ms", e.toString(), backoff);
                sleep(backoff);
                backoff = Math.min(backoff * 2, 5_000);
            }
        }
    }

    int relayBatch() {
        Integer sent = transaction.execute(status -> {
            var rows = jdbc.sql("SELECT id, topic, key, payload::text AS payload FROM outbox"
                            + " ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED")
                    .param(BATCH)
                    .query((rs, n) -> new Row(rs.getLong("id"), rs.getString("topic"), rs.getString("key"),
                            rs.getString("payload")))
                    .list();
            if (rows.isEmpty()) {
                return 0;
            }
            List<Future<?>> acks = new ArrayList<>(rows.size());
            for (var row : rows) {
                acks.add(producer.send(new ProducerRecord<>(row.topic(), row.key(), row.payload())));
            }
            for (var ack : acks) {
                try {
                    ack.get(10, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException("outbox event not acknowledged by Kafka", e);
                }
            }
            var ids = rows.stream().map(Row::id).toArray(Long[]::new);
            jdbc.sql("DELETE FROM outbox WHERE id = ANY(?::bigint[])").param(ids).update();
            return rows.size();
        });
        return sent == null ? 0 : sent;
    }

    private void housekeeping() {
        backlog.set(jdbc.sql("SELECT count(*) FROM outbox").query(Long.class).single());
        jdbc.sql("DELETE FROM processed_events WHERE processed_at < now() - interval '7 days'").update();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void stop() {
        running = false;
        if (worker != null) {
            try {
                worker.join(15_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
