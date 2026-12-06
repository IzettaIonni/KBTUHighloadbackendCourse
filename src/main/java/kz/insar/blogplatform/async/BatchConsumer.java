package kz.insar.blogplatform.async;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.binder.kafka.KafkaClientMetrics;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.context.SmartLifecycle;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * A consumer group on one topic: {@code threads} threads, each its own KafkaConsumer. Kafka gives every partition to
 * one consumer of the group, so more threads (or more consumer pods) than partitions would stay idle.
 * <p>
 * Delivery is <b>at least once</b>: the loop is poll → apply the whole batch in one DB transaction → commit the
 * offsets. A crash between the DB commit and the offset commit delivers the batch again; the handlers are idempotent,
 * so that is harmless. The other order (offsets first) would lose events on a crash.
 * <p>
 * Failures: when a batch fails (e.g. a malformed event, a deadlock), the events are retried one by one with
 * exponential backoff (100, 200, 400 ms); one that still fails goes to the dead letter topic and the partition moves
 * on, instead of one bad event stopping all events behind it.
 */
@Slf4j
public class BatchConsumer implements SmartLifecycle {

    private static final int ATTEMPTS = 3;

    private final String topic;

    private final String group;

    private final int threads;

    private final String bootstrap;

    private final BatchHandler handler;

    private final Producer<String, String> dlqProducer;

    private final MeterRegistry registry;

    /**
     * The topics may not exist yet when the instance starts (TopicCreator retries in the background).
     */
    private final BooleanSupplier topicsReady;

    private final List<KafkaConsumer<String, String>> consumers = new CopyOnWriteArrayList<>();

    private final List<Thread> workers = new ArrayList<>();

    private volatile boolean running;

    private final Counter applied;
    private final Counter deadLettered;
    private final Counter batchFailures;
    private final Timer batchTime;

    public BatchConsumer(String topic, String group, int threads, String bootstrap, BatchHandler handler,
                         Producer<String, String> dlqProducer, BooleanSupplier topicsReady, MeterRegistry registry) {
        this.topic = topic;
        this.group = group;
        this.threads = threads;
        this.bootstrap = bootstrap;
        this.handler = handler;
        this.dlqProducer = dlqProducer;
        this.topicsReady = topicsReady;
        this.registry = registry;
        this.applied = Counter.builder("blog.events.applied").tag("topic", topic).register(registry);
        this.deadLettered = Counter.builder("blog.events.dead_lettered").tag("topic", topic).register(registry);
        this.batchFailures = Counter.builder("blog.events.batch_failures").tag("topic", topic).register(registry);
        this.batchTime = Timer.builder("blog.events.batch").tag("topic", topic)
                .description("time to apply one batch in the database").register(registry);
    }

    @Override
    public void start() {
        running = true;
        for (int i = 0; i < threads; i++) {
            var thread = Thread.ofPlatform().name("consumer-" + topic + "-" + i).start(this::run);
            workers.add(thread);
        }
        log.info("consumer group {} on {}: {} threads", group, topic, threads);
    }

    private void run() {
        while (running && !topicsReady.getAsBoolean()) {
            sleep(1000);
        }
        if (!running) {
            return;
        }
        var consumer = new KafkaConsumer<String, String>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap,
                ConsumerConfig.GROUP_ID_CONFIG, group,
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false,           // offsets only after the DB commit
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 500,               // one DB transaction per up to 500 events
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class));
        consumers.add(consumer);
        // records-lag-max etc. per consumer: the queue that has not been applied yet
        var metrics = new KafkaClientMetrics(consumer);
        metrics.bindTo(registry);
        try (consumer; metrics) {
            consumer.subscribe(List.of(topic));
            while (running) {
                var records = consumer.poll(Duration.ofMillis(500));
                if (records.isEmpty()) {
                    continue;
                }
                List<ConsumerRecord<String, String>> batch = new ArrayList<>(records.count());
                records.forEach(batch::add);
                apply(batch);
                consumer.commitSync();
            }
        } catch (WakeupException e) {
            // stop() woke the consumer up
        } catch (Exception e) {
            log.error("consumer of {} stopped", topic, e);
        }
    }

    private void apply(List<ConsumerRecord<String, String>> batch) {
        try {
            batchTime.record(() -> handler.handle(batch));
            applied.increment(batch.size());
            return;
        } catch (RuntimeException e) {
            batchFailures.increment();
            log.warn("batch of {} events from {} failed ({}), applying them one by one", batch.size(), topic,
                    e.toString());
        }
        for (var record : batch) {
            applyOne(record);
        }
    }

    private void applyOne(ConsumerRecord<String, String> record) {
        long backoff = 100;
        for (int attempt = 1; ; attempt++) {
            try {
                handler.handle(List.of(record));
                applied.increment();
                return;
            } catch (RuntimeException e) {
                if (attempt == ATTEMPTS) {
                    deadLetter(record, e);
                    return;
                }
                sleep(backoff);
                backoff *= 2;
            }
        }
    }

    private void deadLetter(ConsumerRecord<String, String> record, RuntimeException error) {
        var dlq = new ProducerRecord<>(Topics.dlq(topic), record.key(), record.value());
        dlq.headers().add("error", String.valueOf(error).getBytes(StandardCharsets.UTF_8));
        dlq.headers().add("source", (record.topic() + "/" + record.partition() + "/" + record.offset())
                .getBytes(StandardCharsets.UTF_8));
        try {
            dlqProducer.send(dlq).get(10, TimeUnit.SECONDS);
            deadLettered.increment();
            log.error("event {} sent to {}: {}", dlq.headers().lastHeader("source"), Topics.dlq(topic), error.toString());
        } catch (Exception e) {
            // not even the DLQ works: stop here, the offset is not committed and the batch comes again
            throw new IllegalStateException("cannot write to the dead letter topic", e);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Graceful stop: the current batch finishes and its offsets are committed, then the consumers leave the group
     * (their partitions go to the consumers of the other pods at once instead of after the session timeout).
     */
    @Override
    public void stop() {
        running = false;
        consumers.forEach(KafkaConsumer::wakeup);
        for (var worker : workers) {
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
