package kz.insar.blogplatform.async;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.kafka.KafkaClientMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import kz.insar.blogplatform.cache.TwoLevelCache;
import kz.insar.blogplatform.resilience.Resilience;
import kz.insar.blogplatform.services.CommentCounter;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Map;

/**
 * Kafka (profile "pg", {@code blog.kafka.bootstrap} set). What is switched on:
 * <ul>
 *     <li>{@code blog.kafka.likes=async}: likePost publishes to {@link Topics#LIKES} ({@link LikePublisher});</li>
 *     <li>{@code blog.kafka.comments=outbox}: createComment writes its event to the outbox
 *     ({@link OutboxCommentCounter});</li>
 *     <li>{@code blog.kafka.consumers=true}: this instance runs both consumer groups and the outbox relay.
 *     In Kubernetes that is the separate "blog-worker" deployment, so the API pods (scaled by the HPA on CPU)
 *     and the consumers (scaled by partitions) do not take CPU from each other.</li>
 * </ul>
 */
@Configuration
@Profile("pg")
@Conditional(KafkaConfiguredCondition.class)
public class KafkaConfig {

    @Bean
    public KafkaSettings kafkaSettings(@Value("${blog.kafka.bootstrap}") String bootstrap,
                                       @Value("${blog.kafka.likes:sync}") String likes,
                                       @Value("${blog.kafka.comments:sync}") String comments,
                                       @Value("${blog.kafka.consumers:false}") boolean consumers,
                                       @Value("${blog.kafka.consumer-threads:2}") int consumerThreads,
                                       @Value("${blog.kafka.partitions:6}") int partitions,
                                       @Value("${blog.kafka.send-timeout:500ms}") Duration sendTimeout) {
        var settings = new KafkaSettings(bootstrap, likes.equals("async"), comments.equals("outbox"), consumers,
                consumerThreads, partitions, sendTimeout);
        System.out.println("Kafka: " + bootstrap + ", likes=" + likes + ", comments=" + comments
                + ", consumers=" + (consumers ? consumerThreads + " threads per topic" : "off"));
        return settings;
    }

    /**
     * JSON of the events. Not a bean: a JsonMapper bean would replace the one Spring Boot configures for HTTP.
     */
    private static final JsonMapper EVENTS = JsonMapper.builder().build();

    /**
     * One producer per instance, thread-safe and shared (it batches the records of all threads).
     * acks=all + idempotence: an acknowledged event is in the log, and a retry of the producer never duplicates it.
     * max.block.ms = send timeout: with the broker down a request waits at most that long for metadata.
     */
    @Bean(destroyMethod = "close")
    public Producer<String, String> kafkaProducer(KafkaSettings settings, ObjectProvider<MeterRegistry> registry) {
        int timeout = (int) settings.sendTimeout().toMillis();
        var producer = new KafkaProducer<String, String>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, settings.bootstrap(),
                ProducerConfig.ACKS_CONFIG, "all",
                ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true,
                ProducerConfig.LINGER_MS_CONFIG, 2,              // up to 2 ms to fill a batch: fewer, larger requests
                ProducerConfig.MAX_BLOCK_MS_CONFIG, timeout,
                ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, Math.max(timeout, 1000),
                ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, Math.max(timeout, 1000) + 1000,
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class));
        new KafkaClientMetrics(producer).bindTo(registry.getIfAvailable(SimpleMeterRegistry::new));
        return producer;
    }

    @Bean
    public TopicCreator topicCreator(KafkaSettings settings) {
        var creator = new TopicCreator(settings.bootstrap(), settings.partitions());
        creator.startInBackground();
        return creator;
    }

    @Bean
    @ConditionalOnProperty(name = "blog.kafka.likes", havingValue = "async")
    public LikePublisher likePublisher(Producer<String, String> producer, KafkaSettings settings,
                                       Resilience resilience) {
        // a send slower than half the timeout counts as slow for the breaker
        return new LikePublisher(producer, EVENTS, settings.sendTimeout(),
                resilience.circuitBreaker("kafka", settings.sendTimeout().dividedBy(2)));
    }

    @Bean
    @Primary
    @ConditionalOnProperty(name = "blog.kafka.comments", havingValue = "outbox")
    public CommentCounter outboxCommentCounter(JdbcClient jdbc) {
        return new OutboxCommentCounter(jdbc, EVENTS);
    }

    @Bean
    @ConditionalOnProperty(name = "blog.kafka.consumers", havingValue = "true")
    public BatchConsumer likeConsumer(KafkaSettings settings, JdbcClient jdbc, PlatformTransactionManager transactions,
                                      ObjectProvider<TwoLevelCache> cache,
                                      Producer<String, String> producer, TopicCreator topics,
                                      ObjectProvider<MeterRegistry> registry) {
        var handler = new LikeBatchHandler(jdbc, new TransactionTemplate(transactions), EVENTS,
                cache.getIfAvailable());
        return new BatchConsumer(Topics.LIKES, "blog-like-writer", settings.consumerThreads(), settings.bootstrap(),
                handler, producer, topics::isDone, registry.getIfAvailable(SimpleMeterRegistry::new));
    }

    @Bean
    @ConditionalOnProperty(name = "blog.kafka.consumers", havingValue = "true")
    public BatchConsumer commentCountConsumer(KafkaSettings settings, JdbcClient jdbc,
                                              PlatformTransactionManager transactions,
                                              ObjectProvider<TwoLevelCache> cache, Producer<String, String> producer,
                                              TopicCreator topics, ObjectProvider<MeterRegistry> registry) {
        var handler = new CommentCountBatchHandler(jdbc, new TransactionTemplate(transactions), EVENTS,
                cache.getIfAvailable());
        return new BatchConsumer(Topics.COMMENTS, "blog-comment-counter", settings.consumerThreads(),
                settings.bootstrap(), handler, producer, topics::isDone,
                registry.getIfAvailable(SimpleMeterRegistry::new));
    }

    @Bean
    @ConditionalOnProperty(name = "blog.kafka.consumers", havingValue = "true")
    public OutboxRelay outboxRelay(JdbcClient jdbc, PlatformTransactionManager transactions,
                                   Producer<String, String> producer, ObjectProvider<MeterRegistry> registry) {
        return new OutboxRelay(jdbc, new TransactionTemplate(transactions), producer,
                registry.getIfAvailable(SimpleMeterRegistry::new));
    }
}
