package kz.insar.blogplatform.async;

import java.time.Duration;

/**
 * blog.kafka.* (application-pg.yml explains each value).
 */
public record KafkaSettings(String bootstrap, boolean asyncLikes, boolean commentsOutbox, boolean consumers,
                            int consumerThreads, int partitions, Duration sendTimeout) {
}
