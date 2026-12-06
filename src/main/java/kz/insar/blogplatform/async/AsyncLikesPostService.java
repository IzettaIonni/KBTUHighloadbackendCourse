package kz.insar.blogplatform.async;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import kz.insar.blogplatform.domain.Post;
import kz.insar.blogplatform.domain.PostId;
import kz.insar.blogplatform.domain.UserId;
import kz.insar.blogplatform.services.DelegatingPostService;
import kz.insar.blogplatform.services.PostService;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.UUID;

/**
 * likePost through Kafka ({@code blog.kafka.likes=async}): check that the post exists (a cache hit, usually),
 * append the like to the log, answer 202. The database work (insert + counter) is done by
 * {@link LikeBatchHandler} in batches, outside the request.
 * <p>
 * Graceful degradation: if Kafka does not acknowledge in time (or its circuit breaker is open), the like is written
 * synchronously as in SIS #3. Slower, but not lost and not an error.
 */
@Slf4j
public class AsyncLikesPostService extends DelegatingPostService {

    private final LikePublisher publisher;

    private final Counter viaKafka;

    private final Counter viaFallback;

    public AsyncLikesPostService(PostService delegate, LikePublisher publisher, MeterRegistry registry) {
        super(delegate);
        this.publisher = publisher;
        this.viaKafka = Counter.builder("blog.likes").tag("path", "kafka").register(registry);
        this.viaFallback = Counter.builder("blog.likes").tag("path", "sync_fallback").register(registry);
    }

    @Override
    public Post likePost(PostId id, UserId user) {
        var post = delegate.getPost(id);       // 404 for a missing post, like the synchronous path
        try {
            publisher.publish(new LikeEvent(UUID.randomUUID(), id.getId(), user.getId(), Instant.now()));
            viaKafka.increment();
            return post;
        } catch (LikePublisher.KafkaUnavailableException | CallNotPermittedException e) {
            viaFallback.increment();
            log.debug("kafka unavailable, like written synchronously: {}", e.toString());
            return delegate.likePost(id, user);
        }
    }

    @Override
    public boolean likesAreAsync() {
        return true;
    }
}
