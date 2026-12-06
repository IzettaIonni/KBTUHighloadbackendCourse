package kz.insar.blogplatform.cache;

import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import kz.insar.blogplatform.repositories.entities.PostEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.lang.Nullable;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TwoLevelCacheTest {

    static final Duration TTL = Duration.ofSeconds(60);

    /**
     * Redis replaced by a map; {@code down} simulates an unavailable Redis the way RedisRemoteCache reports it
     * (a miss, writes skipped).
     */
    static final class FakeRemote implements RemoteCache {
        final Map<String, String> values = new ConcurrentHashMap<>();
        final Map<String, Duration> ttls = new ConcurrentHashMap<>();
        final AtomicInteger gets = new AtomicInteger();
        volatile boolean down;

        @Override
        @Nullable
        public String get(String key) {
            gets.incrementAndGet();
            return down ? null : values.get(key);
        }

        @Override
        public void set(String key, String value, Duration ttl) {
            if (!down) {
                values.put(key, value);
                ttls.put(key, ttl);
            }
        }

        @Override
        public void delete(String key) {
            if (!down) {
                values.remove(key);
            }
        }
    }

    private final FakeRemote remote = new FakeRemote();

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private TwoLevelCache cache(boolean withLocal, double jitter) {
        var local = withLocal
                ? Caffeine.newBuilder().expireAfterWrite(Duration.ofMinutes(1)).<String, Optional<Object>>build()
                : null;
        return new TwoLevelCache(remote, local, JsonMapper.builder().build(), jitter, registry);
    }

    private static PostEntity post(long id, long likes) {
        var entity = PostEntity.builder().postId(id).authorId("u1").text("post " + id)
                .createdAt(Instant.parse("2026-12-01T10:00:00.123Z")).build();
        entity.getLikeCount().set(likes);
        return entity;
    }

    @AfterEach
    void tearDown() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void testGet_ShouldLoadOnceThenServeFromRedis() {
        var cache = cache(false, 0);
        var loads = new AtomicInteger();

        var first = cache.get("post:1", PostEntity.class, TTL, () -> {
            loads.incrementAndGet();
            return Optional.of(post(1, 5));
        });
        var second = cache.get("post:1", PostEntity.class, TTL, () -> {
            loads.incrementAndGet();
            return Optional.of(post(1, 99));
        });

        assertEquals(1, loads.get());
        assertEquals(5, first.orElseThrow().getLikeCount().get());
        // read back from the JSON in "Redis": all fields survive the round trip
        assertEquals(5, second.orElseThrow().getLikeCount().get());
        assertEquals(Instant.parse("2026-12-01T10:00:00.123Z"), second.get().getCreatedAt());
        assertEquals(TTL, remote.ttls.get("post:1"));
    }

    @Test
    void testGet_ShouldServeLocalLevelWithoutAskingRedis() {
        var cache = cache(true, 0);
        cache.get("post:1", PostEntity.class, TTL, () -> Optional.of(post(1, 5)));
        int redisCalls = remote.gets.get();

        var again = cache.get("post:1", PostEntity.class, TTL, () -> fail("must not load"));

        assertEquals(5, again.orElseThrow().getLikeCount().get());
        assertEquals(redisCalls, remote.gets.get());
    }

    @Test
    void testGet_ShouldCacheMissingValueWithItsOwnTtl() {
        var cache = cache(false, 0);
        var loads = new AtomicInteger();
        var missingTtl = Duration.ofSeconds(5);

        for (int i = 0; i < 3; i++) {
            var value = cache.get("post:42", PostEntity.class, TTL, missingTtl, () -> {
                loads.incrementAndGet();
                return Optional.empty();
            });
            assertTrue(value.isEmpty());
        }

        assertEquals(1, loads.get());
        assertEquals(TwoLevelCache.ABSENT, remote.values.get("post:42"));
        assertEquals(missingTtl, remote.ttls.get("post:42"));
    }

    @Test
    void testGet_ShouldLoadOnceForConcurrentMisses() throws Exception {
        var cache = cache(false, 0);
        var loads = new AtomicInteger();
        var loaderStarted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        int threads = 16;
        var executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Optional<PostEntity>>> results = new ArrayList<>();
            // the first caller starts loading and blocks inside the loader
            results.add(executor.submit(() -> cache.get("post:7", PostEntity.class, TTL, () -> {
                loads.incrementAndGet();
                loaderStarted.countDown();
                await(release);
                return Optional.of(post(7, 1));
            })));
            assertTrue(loaderStarted.await(5, TimeUnit.SECONDS));
            // the others miss while it loads
            for (int i = 1; i < threads; i++) {
                results.add(executor.submit(() -> cache.get("post:7", PostEntity.class, TTL, () -> {
                    loads.incrementAndGet();
                    return Optional.of(post(7, 1));
                })));
            }
            Thread.sleep(200);
            release.countDown();
            for (var result : results) {
                assertEquals(7L, result.get(5, TimeUnit.SECONDS).orElseThrow().getPostId());
            }
        } finally {
            executor.shutdownNow();
        }
        // stampede protection: the waiting callers either shared the load or found the value in Redis afterwards
        assertEquals(1, loads.get());
    }

    @Test
    void testGet_ShouldReadDatabaseWhenRedisIsDown() {
        var cache = cache(false, 0);
        remote.down = true;
        var loads = new AtomicInteger();

        for (int i = 0; i < 3; i++) {
            var value = cache.get("post:1", PostEntity.class, TTL, () -> {
                loads.incrementAndGet();
                return Optional.of(post(1, 5));
            });
            assertEquals(5, value.orElseThrow().getLikeCount().get());
        }

        // no cache, no error: every request reads Postgres
        assertEquals(3, loads.get());
    }

    @Test
    void testGet_ShouldPassLoaderExceptionToAllWaiters() {
        var cache = cache(false, 0);

        assertThrows(IllegalStateException.class, () -> cache.get("post:1", PostEntity.class, TTL,
                () -> {
                    throw new IllegalStateException("db down");
                }));
        // the failed load is not cached
        var value = cache.get("post:1", PostEntity.class, TTL, () -> Optional.of(post(1, 1)));
        assertTrue(value.isPresent());
    }

    @Test
    void testEvict_ShouldRemoveBothLevelsAtOnceOutsideTransaction() {
        var cache = cache(true, 0);
        cache.get("post:1", PostEntity.class, TTL, () -> Optional.of(post(1, 5)));

        cache.evict("post:1");

        assertFalse(remote.values.containsKey("post:1"));
        var reloaded = cache.get("post:1", PostEntity.class, TTL, () -> Optional.of(post(1, 6)));
        assertEquals(6, reloaded.orElseThrow().getLikeCount().get());
    }

    @Test
    void testEvict_ShouldWaitForCommitInsideTransaction() {
        var cache = cache(false, 0);
        cache.get("post:1", PostEntity.class, TTL, () -> Optional.of(post(1, 5)));
        TransactionSynchronizationManager.initSynchronization();

        cache.evict("post:1");
        assertTrue(remote.values.containsKey("post:1"), "evicted before the commit");

        for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations()) {
            synchronization.afterCommit();
        }
        assertFalse(remote.values.containsKey("post:1"));
    }

    @Test
    void testJitter_ShouldStayWithinBounds() {
        var cache = cache(false, 0.1);
        for (int i = 0; i < 1000; i++) {
            long millis = cache.jitter(Duration.ofSeconds(10)).toMillis();
            assertTrue(millis >= 9_000 && millis <= 11_000, "jittered ttl " + millis);
        }
    }

    @Test
    void testMetrics_ShouldCountHitsAndMisses() {
        var cache = cache(false, 0);
        cache.get("post:1", PostEntity.class, TTL, () -> Optional.of(post(1, 5)));
        cache.get("post:1", PostEntity.class, TTL, () -> Optional.of(post(1, 5)));

        assertEquals(1.0, registry.get("blog.cache.requests").tags("level", "redis", "result", "miss").counter().count());
        assertEquals(1.0, registry.get("blog.cache.requests").tags("level", "redis", "result", "hit").counter().count());
        assertEquals(1.0, registry.get("blog.cache.loads").counter().count());
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
