package kz.insar.blogplatform.cache;

import kz.insar.blogplatform.domain.PostCursor;
import kz.insar.blogplatform.repositories.PostRepository;
import kz.insar.blogplatform.repositories.entities.PostEntity;
import org.springframework.lang.Nullable;

import java.util.List;
import java.util.Optional;

/**
 * Cache-aside in front of the posts table. The service is unchanged: it calls the repository as before. A hit costs
 * no database connection; a miss queries Postgres in its own short read-only transaction, and a write transaction
 * skips the cache (see {@link CacheReads}).
 * <ul>
 *     <li>post by id: evicted on every counter change (after the commit);</li>
 *     <li>feed pages: not evicted, a short TTL instead. A new post changes only the first page (1 s TTL); deeper
 *     pages never get new posts (keyset order by created_at), only their counters age (30 s).</li>
 * </ul>
 */
public class CachingPostRepository implements PostRepository {

    /**
     * A cached page; a record, so Jackson stores and reads it without annotations.
     */
    public record PostRows(List<PostEntity> rows) {
    }

    private final PostRepository delegate;

    private final CacheReads cache;

    private final CacheSettings settings;

    public CachingPostRepository(PostRepository delegate, CacheReads cache, CacheSettings settings) {
        this.delegate = delegate;
        this.cache = cache;
        this.settings = settings;
    }

    @Override
    public PostEntity save(PostEntity entity) {
        return delegate.save(entity);
    }

    @Override
    public Optional<PostEntity> findById(Long id) {
        return cache.get(CacheKeys.post(id), PostEntity.class, settings.postTtl(), settings.missingTtl(),
                () -> delegate.findById(id));
    }

    @Override
    public List<PostEntity> findPage(@Nullable PostCursor after, int limit) {
        var ttl = after == null ? settings.feedFirstTtl() : settings.feedTtl();
        return cache.get(CacheKeys.feed(after, limit), PostRows.class, ttl, ttl,
                        () -> Optional.of(new PostRows(delegate.findPage(after, limit))))
                .map(PostRows::rows)
                .orElseGet(List::of);
    }

    @Override
    public Optional<PostEntity> incrementLikeCount(Long id) {
        var result = delegate.incrementLikeCount(id);
        cache.evict(CacheKeys.post(id));
        return result;
    }

    @Override
    public Optional<PostEntity> incrementCommentCount(Long id) {
        var result = delegate.incrementCommentCount(id);
        cache.evict(CacheKeys.post(id));
        return result;
    }

    @Override
    public long count() {
        return delegate.count();
    }

    @Override
    public void deleteAll() {
        delegate.deleteAll();
    }
}
