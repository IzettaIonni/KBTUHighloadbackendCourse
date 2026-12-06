package kz.insar.blogplatform.cache;

import org.springframework.lang.Nullable;

import java.time.Duration;

/**
 * The shared cache of all instances (Redis). Values are JSON strings.
 * <p>
 * Every method must be safe when the cache is down: {@link #get} then answers "miss" and writes are skipped,
 * so a broken cache costs a database query, never a failed request.
 */
public interface RemoteCache {

    /**
     * @return the stored JSON, or null on a miss (or when the cache is unavailable)
     */
    @Nullable
    String get(String key);

    void set(String key, String value, Duration ttl);

    void delete(String key);
}
