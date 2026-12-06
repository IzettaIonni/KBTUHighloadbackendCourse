package kz.insar.blogplatform.resilience;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import kz.insar.blogplatform.domain.PostCreate;
import kz.insar.blogplatform.domain.PostId;
import kz.insar.blogplatform.domain.PostPageParams;
import kz.insar.blogplatform.domain.UserId;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class GuardedPostServiceTest {

    private final RecordingPostService core = new RecordingPostService();

    private static PostCreate newPost() {
        return PostCreate.builder().author(UserId.of("u1")).text("hello").build();
    }

    @Test
    void testRateLimiter_ShouldRejectWritesAboveTheLimitButNotReads() {
        var limiter = RateLimiter.of("writes", RateLimiterConfig.custom()
                .limitRefreshPeriod(Duration.ofSeconds(10)).limitForPeriod(2).timeoutDuration(Duration.ZERO).build());
        var service = new GuardedPostService(core, limiter, null);

        service.createPost(newPost(), null);
        service.likePost(PostId.of(1L), UserId.of("u2"));
        assertThrows(RequestNotPermitted.class, () -> service.createPost(newPost(), null));
        assertThrows(RequestNotPermitted.class, () -> service.likePost(PostId.of(1L), UserId.of("u3")));

        assertEquals(2, core.writes.get());
        // reads are never limited
        for (int i = 0; i < 10; i++) {
            service.getPost(PostId.of(1L));
            service.listPosts(PostPageParams.builder().limit(20).build());
        }
        assertEquals(20, core.reads.get());
    }

    @Test
    void testBulkhead_ShouldRejectWriteWhenAllSlotsAreBusy() throws Exception {
        var bulkhead = Bulkhead.of("writes", BulkheadConfig.custom()
                .maxConcurrentCalls(1).maxWaitDuration(Duration.ofMillis(10)).build());
        var service = new GuardedPostService(core, null, bulkhead);
        core.holdWrites = new CountDownLatch(1);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var slow = executor.submit(() -> service.createPost(newPost(), null));
            assertTrue(core.writeStarted.await(5, TimeUnit.SECONDS));

            // the only slot is taken by the slow write: fail fast instead of queueing
            assertThrows(BulkheadFullException.class, () -> service.likePost(PostId.of(1L), UserId.of("u2")));
            // reads still pass
            assertNotNull(service.getPost(PostId.of(1L)));

            core.holdWrites.countDown();
            slow.get(5, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
        // the slot is free again
        service.likePost(PostId.of(1L), UserId.of("u2"));
        assertEquals(2, core.writes.get());
    }

    @Test
    void testResilience_ShouldCreateNothingWhenDisabled() {
        var resilience = new Resilience(false, 10, 2, Duration.ofMillis(10), new SimpleMeterRegistry());

        assertFalse(resilience.isEnabled());
        assertNull(resilience.writeLimiter());
        assertNull(resilience.writeBulkhead());
        assertNull(resilience.circuitBreaker("redis", Duration.ofMillis(25)));
    }

    @Test
    void testResilience_ShouldCreatePatternsWhenEnabled() {
        var resilience = new Resilience(true, 10, 2, Duration.ofMillis(10), new SimpleMeterRegistry());

        assertNotNull(resilience.writeLimiter());
        assertEquals(2, resilience.writeBulkhead().getBulkheadConfig().getMaxConcurrentCalls());
        var breaker = resilience.circuitBreaker("redis", Duration.ofMillis(25));
        assertNotNull(breaker);
        // the same breaker for the same dependency
        assertSame(breaker, resilience.circuitBreaker("redis", Duration.ofMillis(25)));
    }
}
