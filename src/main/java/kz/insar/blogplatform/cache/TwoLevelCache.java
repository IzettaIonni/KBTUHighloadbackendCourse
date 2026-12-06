package kz.insar.blogplatform.cache;

import com.github.benmanes.caffeine.cache.Cache;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.Nullable;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * Cache-aside in two levels: L1 in the memory of this instance (Caffeine, ~1 s), L2 shared by all instances (Redis).
 * <pre>
 *   get(key): L1 hit → return
 *             L2 hit → put into L1, return
 *             miss   → ONE caller of this instance loads from the database (single flight), puts into L2 and L1
 * </pre>
 * Design points the report explains:
 * <ul>
 *     <li><b>stampede protection</b>: when a hot key expires, the requests of this instance that miss together
 *     wait for one database load instead of sending N identical queries ({@link #inFlight}); across instances
 *     at most one load per instance, and the jittered TTL keeps keys loaded together from expiring together;</li>
 *     <li><b>negative caching</b>: "this post does not exist" is cached too (JSON {@code null}) for a short TTL;</li>
 *     <li><b>invalidation after commit</b>: {@link #evict} inside a transaction runs after the commit; evicting before
 *     it would let a concurrent reader put the old row back into the cache until the TTL ends;</li>
 *     <li><b>degradation</b>: {@link RemoteCache} answers "miss" when Redis is down, so the database serves.</li>
 * </ul>
 */
@Slf4j
public class TwoLevelCache implements AutoCloseable {

    /**
     * Stored for a cached "not found": JSON null.
     */
    static final String ABSENT = "null";

    @Nullable
    private final RemoteCache remote;

    @Nullable
    private final Cache<String, Optional<Object>> local;

    private final JsonMapper jsonMapper;

    private final double ttlJitter;

    private final ConcurrentHashMap<String, CompletableFuture<Optional<Object>>> inFlight = new ConcurrentHashMap<>();

    private final Counter localHits;
    private final Counter localMisses;
    private final Counter remoteHits;
    private final Counter remoteMisses;
    private final Counter loads;
    private final Counter sharedLoads;

    public TwoLevelCache(@Nullable RemoteCache remote, @Nullable Cache<String, Optional<Object>> local,
                         JsonMapper jsonMapper, double ttlJitter, MeterRegistry registry) {
        this.remote = remote;
        this.local = local;
        this.jsonMapper = jsonMapper;
        this.ttlJitter = ttlJitter;
        // blog_cache_requests_total{level, result}: hit ratio per level = hit / (hit + miss)
        this.localHits = counter(registry, "local", "hit");
        this.localMisses = counter(registry, "local", "miss");
        this.remoteHits = counter(registry, "redis", "hit");
        this.remoteMisses = counter(registry, "redis", "miss");
        this.loads = Counter.builder("blog.cache.loads").description("database loads after a miss")
                .register(registry);
        this.sharedLoads = Counter.builder("blog.cache.loads.shared")
                .description("misses that waited for the load of another request (stampede protection)")
                .register(registry);
    }

    private static Counter counter(MeterRegistry registry, String level, String result) {
        return Counter.builder("blog.cache.requests").tag("level", level).tag("result", result).register(registry);
    }

    public <T> Optional<T> get(String key, Class<T> type, Duration ttl, Supplier<Optional<T>> loader) {
        return get(key, type, ttl, ttl, loader);
    }

    public <T> Optional<T> get(String key, Class<T> type, Duration ttl, Duration missingTtl,
                               Supplier<Optional<T>> loader) {
        return get(key, jsonMapper.constructType(type), ttl, missingTtl, loader);
    }

    /**
     * @param ttl        TTL of a found value in Redis
     * @param missingTtl TTL of "not found" in Redis
     * @param loader     the database query; Optional.empty() means "does not exist"
     */
    @SuppressWarnings("unchecked")
    public <T> Optional<T> get(String key, JavaType type, Duration ttl, Duration missingTtl,
                               Supplier<Optional<T>> loader) {
        if (local != null) {
            var cached = local.getIfPresent(key);
            if (cached != null) {
                localHits.increment();
                return (Optional<T>) (Optional<?>) cached;
            }
            localMisses.increment();
        }
        var fromRemote = readRemote(key, type);
        if (fromRemote != null) {
            putLocal(key, fromRemote);
            return (Optional<T>) (Optional<?>) fromRemote;
        }
        return (Optional<T>) (Optional<?>) loadOnce(key, ttl, missingTtl, (Supplier<Optional<Object>>) (Supplier<?>) loader);
    }

    /**
     * @return null on a miss
     */
    @Nullable
    private Optional<Object> readRemote(String key, JavaType type) {
        if (remote == null) {
            return null;
        }
        var json = remote.get(key);
        if (json == null) {
            remoteMisses.increment();
            return null;
        }
        try {
            remoteHits.increment();
            return Optional.ofNullable(jsonMapper.readValue(json, type));
        } catch (JacksonException e) {
            // e.g. a value written by an older version of the class: treat as a miss, the load overwrites it
            log.warn("unreadable cache value for {}: {}", key, e.getMessage());
            return null;
        }
    }

    /**
     * Single flight: the first caller of a key loads, the callers that come while it loads wait for its result.
     */
    private Optional<Object> loadOnce(String key, Duration ttl, Duration missingTtl, Supplier<Optional<Object>> loader) {
        var own = new CompletableFuture<Optional<Object>>();
        var running = inFlight.putIfAbsent(key, own);
        if (running != null) {
            sharedLoads.increment();
            try {
                return running.join();
            } catch (CompletionException e) {
                throw rethrow(e);
            }
        }
        try {
            loads.increment();
            var value = loader.get();
            writeRemote(key, value, value.isPresent() ? ttl : missingTtl);
            putLocal(key, value);
            own.complete(value);
            return value;
        } catch (RuntimeException e) {
            own.completeExceptionally(e);
            throw e;
        } finally {
            inFlight.remove(key, own);
        }
    }

    private void writeRemote(String key, Optional<Object> value, Duration ttl) {
        if (remote == null) {
            return;
        }
        String json;
        try {
            json = value.isPresent() ? jsonMapper.writeValueAsString(value.get()) : ABSENT;
        } catch (JacksonException e) {
            log.warn("cannot serialize cache value for {}: {}", key, e.getMessage());
            return;
        }
        remote.set(key, json, jitter(ttl));
    }

    private void putLocal(String key, Optional<Object> value) {
        if (local != null) {
            local.put(key, value);
        }
    }

    /**
     * ttl ± ttlJitter, at least 1 ms.
     */
    Duration jitter(Duration ttl) {
        if (ttlJitter <= 0) {
            return ttl;
        }
        double factor = 1 + ThreadLocalRandom.current().nextDouble(-ttlJitter, ttlJitter);
        return Duration.ofMillis(Math.max(1, Math.round(ttl.toMillis() * factor)));
    }

    /**
     * Removes the key from both levels; inside a transaction after its commit.
     * L1 of the OTHER instances keeps the old value up to {@code blog.cache.local-ttl}: that is the staleness bound
     * the local level costs.
     */
    public void evict(String key) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evictNow(key);
                }
            });
        } else {
            evictNow(key);
        }
    }

    public void evictNow(String key) {
        if (local != null) {
            local.invalidate(key);
        }
        if (remote != null) {
            remote.delete(key);
        }
    }

    @Override
    public void close() throws Exception {
        if (remote instanceof AutoCloseable closeable) {
            closeable.close();
        }
    }

    private static RuntimeException rethrow(CompletionException e) {
        if (e.getCause() instanceof RuntimeException runtime) {
            return runtime;
        }
        return e;
    }
}
