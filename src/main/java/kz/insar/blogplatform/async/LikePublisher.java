package kz.insar.blogplatform.async;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.lang.Nullable;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Sends a like to Kafka and waits for the acknowledgement of the broker (acks=all), at most
 * {@code blog.kafka.send-timeout}: when likePost answers 202, the like is durably in the log and will be applied
 * even if this instance dies right after. Throws when it is not; the caller falls back to the synchronous write.
 */
public class LikePublisher {

    private final Producer<String, String> producer;

    private final JsonMapper jsonMapper;

    private final Duration timeout;

    @Nullable
    private final CircuitBreaker circuitBreaker;

    public LikePublisher(Producer<String, String> producer, JsonMapper jsonMapper, Duration timeout,
                         @Nullable CircuitBreaker circuitBreaker) {
        this.producer = producer;
        this.jsonMapper = jsonMapper;
        this.timeout = timeout;
        this.circuitBreaker = circuitBreaker;
    }

    public void publish(LikeEvent event) {
        if (circuitBreaker == null) {
            send(event);
        } else {
            circuitBreaker.executeRunnable(() -> send(event));
        }
    }

    private void send(LikeEvent event) {
        var record = new ProducerRecord<>(Topics.LIKES, String.valueOf(event.postId()),
                jsonMapper.writeValueAsString(event));
        try {
            producer.send(record).get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new KafkaUnavailableException("interrupted", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new KafkaUnavailableException("like not acknowledged by Kafka: " + e, e);
        } catch (RuntimeException e) {
            // max.block.ms passed while waiting for metadata: the broker is not reachable
            throw new KafkaUnavailableException("like not sent to Kafka: " + e, e);
        }
    }

    public static class KafkaUnavailableException extends RuntimeException {
        public KafkaUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
