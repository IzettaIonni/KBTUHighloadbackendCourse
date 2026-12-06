package kz.insar.blogplatform.config;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import kz.insar.blogplatform.async.AsyncLikesPostService;
import kz.insar.blogplatform.async.LikePublisher;
import kz.insar.blogplatform.repositories.PostRepository;
import kz.insar.blogplatform.resilience.GuardedPostService;
import kz.insar.blogplatform.resilience.Resilience;
import kz.insar.blogplatform.services.CommentCounter;
import kz.insar.blogplatform.services.PostService;
import kz.insar.blogplatform.services.impl.DirectCommentCounter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * The PostService the controller gets. Without the SIS #4 settings it is PostServiceImpl itself; with them:
 * <pre>
 *   controller → rate limiter (writes) → async likes (Kafka) → bulkhead (writes) → PostServiceImpl (@Transactional)
 *                                                                                  → caching repositories → Postgres
 * </pre>
 */
@Configuration
public class ServiceChainConfig {

    @Bean
    @Primary
    public PostService blogPostService(@Qualifier("postServiceImpl") PostService core, Resilience resilience,
                                       ObjectProvider<LikePublisher> likePublisher,
                                       ObjectProvider<MeterRegistry> registry) {
        PostService service = core;
        if (resilience.writeBulkhead() != null) {
            service = new GuardedPostService(service, null, resilience.writeBulkhead());
        }
        var publisher = likePublisher.getIfAvailable();
        if (publisher != null) {
            service = new AsyncLikesPostService(service, publisher, registry.getIfAvailable(SimpleMeterRegistry::new));
        }
        if (resilience.writeLimiter() != null) {
            service = new GuardedPostService(service, resilience.writeLimiter(), null);
        }
        return service;
    }

    /**
     * The default; KafkaConfig defines a @Primary outbox counter when blog.kafka.comments=outbox.
     */
    @Bean
    public CommentCounter directCommentCounter(PostRepository postRepository) {
        return new DirectCommentCounter(postRepository);
    }
}
