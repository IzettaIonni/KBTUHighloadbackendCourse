package kz.insar.blogplatform.cache;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.*;

class RedisRemoteCacheTest {

    /**
     * Redis unreachable and connecting hangs (a non-routable address: the TCP handshake gets no answer): requests must not wait for the connection attempts, which run
     * in the background. Regression: connecting on the request thread under a lock made every request queue behind it.
     */
    @Test
    void testGet_ShouldMissAtOnceWhileNotConnected() throws Exception {
        var registry = new SimpleMeterRegistry();
        try (var cache = new RedisRemoteCache("redis://10.255.255.1:6379", Duration.ofMillis(50), null, registry)) {
            var executor = Executors.newFixedThreadPool(32);
            try {
                long start = System.nanoTime();
                var results = new ArrayList<Future<String>>();
                for (int i = 0; i < 320; i++) {
                    results.add(executor.submit(() -> cache.get("post:1")));
                }
                for (var result : results) {
                    assertNull(result.get(5, TimeUnit.SECONDS));
                }
                long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                assertTrue(millis < 1000, "320 misses took " + millis + " ms");
            } finally {
                executor.shutdownNow();
            }
            cache.set("post:1", "{}", Duration.ofSeconds(1));   // a write is skipped, not thrown
            assertEquals(321.0, registry.get("blog.cache.redis.errors").counter().count());
        }
    }
}
