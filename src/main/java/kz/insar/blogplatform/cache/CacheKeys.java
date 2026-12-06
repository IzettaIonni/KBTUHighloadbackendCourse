package kz.insar.blogplatform.cache;

import kz.insar.blogplatform.domain.CommentCursor;
import kz.insar.blogplatform.domain.PostCursor;
import org.springframework.lang.Nullable;

/**
 * Names of the cache keys; one place, so the writers that evict (repositories, Kafka consumers) and the readers
 * agree on them.
 */
public final class CacheKeys {

    private CacheKeys() {
    }

    public static String post(long id) {
        return "post:" + id;
    }

    /**
     * A page of the feed: the cursor is part of the key, so every page is cached on its own.
     */
    public static String feed(@Nullable PostCursor after, int limit) {
        return "feed:" + limit + ":" + (after == null ? "first"
                : after.getCreatedAt().toEpochMilli() + ":" + after.getId().getId());
    }

    public static String comments(long postId, @Nullable CommentCursor after, int limit) {
        return "comments:" + postId + ":" + limit + ":" + (after == null ? "first"
                : after.getCreatedAt().toEpochMilli() + ":" + after.getId().getId());
    }
}
