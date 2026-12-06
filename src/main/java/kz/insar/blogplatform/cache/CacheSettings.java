package kz.insar.blogplatform.cache;

import java.time.Duration;

/**
 * TTLs of blog.cache.* (application-pg.yml explains each value).
 */
public record CacheSettings(Duration postTtl, Duration feedFirstTtl, Duration feedTtl, Duration commentsTtl,
                            Duration missingTtl) {
}
