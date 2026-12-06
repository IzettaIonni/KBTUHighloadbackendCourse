package kz.insar.blogplatform.cache;

import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.cache.CaffeineCacheMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import kz.insar.blogplatform.repositories.impl.PgCommentRepository;
import kz.insar.blogplatform.repositories.impl.PgPostRepository;
import kz.insar.blogplatform.resilience.Resilience;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Optional;

/**
 * The cache (profile "pg", {@code blog.cache.enabled=true}): the caching repositories become the primary
 * PostRepository / CommentRepository and wrap the Postgres ones.
 * Levels: {@code blog.cache.redis-url} (shared, Redis) and {@code blog.cache.local} (per instance, Caffeine).
 */
@Configuration
@Profile("pg")
@ConditionalOnProperty(name = "blog.cache.enabled", havingValue = "true")
public class CacheConfig {

    @Bean(destroyMethod = "close")
    public TwoLevelCache twoLevelCache(@Value("${blog.cache.redis-url:}") String redisUrl,
                                       @Value("${blog.cache.redis-timeout:50ms}") Duration redisTimeout,
                                       @Value("${blog.cache.local:false}") boolean local,
                                       @Value("${blog.cache.local-ttl:1s}") Duration localTtl,
                                       @Value("${blog.cache.local-size:20000}") long localSize,
                                       @Value("${blog.cache.ttl-jitter:0.1}") double ttlJitter,
                                       Resilience resilience,
                                       ObjectProvider<MeterRegistry> registryProvider) {
        var registry = registryProvider.getIfAvailable(SimpleMeterRegistry::new);
        RedisRemoteCache redis = null;
        if (!redisUrl.isBlank()) {
            // a Redis call slower than its timeout fails anyway; "slow" for the circuit breaker is half of it
            redis = new RedisRemoteCache(redisUrl, redisTimeout,
                    resilience.circuitBreaker("redis", redisTimeout.dividedBy(2)), registry);
        }
        com.github.benmanes.caffeine.cache.Cache<String, Optional<Object>> localCache = null;
        if (local) {
            localCache = Caffeine.newBuilder()
                    .maximumSize(localSize)
                    .expireAfterWrite(localTtl)
                    .recordStats()
                    .build();
            CaffeineCacheMetrics.monitor(registry, localCache, "local");
        }
        System.out.println("Cache: redis=" + (redis != null ? redisUrl : "off")
                + ", local=" + (local ? "caffeine " + localTtl : "off"));
        return new TwoLevelCache(redis, localCache, JsonMapper.builder().build(), ttlJitter, registry);
    }

    @Bean
    public CacheSettings cacheSettings(@Value("${blog.cache.post-ttl:60s}") Duration postTtl,
                                       @Value("${blog.cache.feed-first-ttl:1s}") Duration feedFirstTtl,
                                       @Value("${blog.cache.feed-ttl:30s}") Duration feedTtl,
                                       @Value("${blog.cache.comments-ttl:5s}") Duration commentsTtl,
                                       @Value("${blog.cache.missing-ttl:5s}") Duration missingTtl) {
        return new CacheSettings(postTtl, feedFirstTtl, feedTtl, commentsTtl, missingTtl);
    }

    @Bean
    public CacheReads cacheReads(TwoLevelCache cache, PlatformTransactionManager transactions) {
        return new CacheReads(cache, transactions);
    }

    @Bean
    @Primary
    public CachingPostRepository cachingPostRepository(PgPostRepository postgres, CacheReads cache,
                                                       CacheSettings settings) {
        return new CachingPostRepository(postgres, cache, settings);
    }

    @Bean
    @Primary
    public CachingCommentRepository cachingCommentRepository(PgCommentRepository postgres, CacheReads cache,
                                                             CacheSettings settings) {
        return new CachingCommentRepository(postgres, cache, settings);
    }
}
