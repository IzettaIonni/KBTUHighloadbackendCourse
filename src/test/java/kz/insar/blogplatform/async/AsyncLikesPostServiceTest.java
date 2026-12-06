package kz.insar.blogplatform.async;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import kz.insar.blogplatform.domain.PostId;
import kz.insar.blogplatform.domain.UserId;
import kz.insar.blogplatform.domain.exceptions.ObjectNotFoundException;
import kz.insar.blogplatform.resilience.RecordingPostService;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class AsyncLikesPostServiceTest {

    private final JsonMapper json = JsonMapper.builder().build();

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final RecordingPostService core = new RecordingPostService();

    private static MockProducer<String, String> producer() {
        // autoComplete: every send is acknowledged at once
        return new MockProducer<>(true, null, new StringSerializer(), new StringSerializer());
    }

    /**
     * A publisher whose broker never answers: the like is not acknowledged within the timeout.
     */
    private static LikePublisher silentKafka(CircuitBreaker breaker) {
        var neverAcknowledges = new MockProducer<>(false, null, new StringSerializer(), new StringSerializer());
        return new LikePublisher(neverAcknowledges, JsonMapper.builder().build(), Duration.ofMillis(20), breaker);
    }

    @Test
    void testLike_ShouldPublishEventKeyedByPostAndNotTouchTheDatabase() {
        var producer = producer();
        var service = new AsyncLikesPostService(core, new LikePublisher(producer, json, Duration.ofSeconds(1), null),
                registry);

        var post = service.likePost(PostId.of(42L), UserId.of("alice"));

        assertEquals(42L, post.getId().getId());
        assertTrue(service.likesAreAsync());
        assertEquals(0, core.likes.get(), "the like must not be written synchronously");
        assertEquals(1, core.reads.get(), "the post is checked to exist");
        assertEquals(1, producer.history().size());
        var record = producer.history().get(0);
        assertEquals(Topics.LIKES, record.topic());
        assertEquals("42", record.key());
        var event = json.readValue(record.value(), LikeEvent.class);
        assertEquals(42L, event.postId());
        assertEquals("alice", event.userId());
        assertNotNull(event.eventId());
    }

    @Test
    void testLike_ShouldFallBackToSynchronousWriteWhenKafkaDoesNotAcknowledge() {
        var service = new AsyncLikesPostService(core, silentKafka(null), registry);

        service.likePost(PostId.of(1L), UserId.of("alice"));

        assertEquals(1, core.likes.get());
        assertEquals(1.0, registry.get("blog.likes").tag("path", "sync_fallback").counter().count());
    }

    @Test
    void testLike_ShouldSkipKafkaWhileCircuitIsOpen() {
        var breaker = CircuitBreaker.of("kafka", CircuitBreakerConfig.custom()
                .slidingWindowSize(4).minimumNumberOfCalls(4).failureRateThreshold(50)
                .waitDurationInOpenState(Duration.ofMinutes(1)).build());
        var service = new AsyncLikesPostService(core, silentKafka(breaker), registry);

        for (int i = 0; i < 10; i++) {
            service.likePost(PostId.of(1L), UserId.of("user-" + i));
        }

        assertEquals(10, core.likes.get(), "every like still written, synchronously");
        assertEquals(CircuitBreaker.State.OPEN, breaker.getState());
        // after 4 failed sends the breaker opened: the other 6 did not wait for Kafka at all
        assertEquals(4, breaker.getMetrics().getNumberOfFailedCalls());
        assertEquals(6, breaker.getMetrics().getNumberOfNotPermittedCalls());
    }

    @Test
    void testLike_ShouldNotPublishForMissingPost() {
        var producer = producer();
        var missing = new RecordingPostService() {
            @Override
            public kz.insar.blogplatform.domain.Post getPost(PostId id) {
                throw new ObjectNotFoundException("post is not found: " + id);
            }
        };
        var service = new AsyncLikesPostService(missing, new LikePublisher(producer, json, Duration.ofSeconds(1), null),
                registry);

        assertThrows(ObjectNotFoundException.class, () -> service.likePost(PostId.of(9L), UserId.of("alice")));
        assertTrue(producer.history().isEmpty());
    }
}
