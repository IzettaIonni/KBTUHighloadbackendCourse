package kz.insar.blogplatform.cache;

import kz.insar.blogplatform.domain.CommentCursor;
import kz.insar.blogplatform.repositories.CommentRepository;
import kz.insar.blogplatform.repositories.entities.CommentEntity;
import org.springframework.lang.Nullable;

import java.util.List;
import java.util.Optional;

/**
 * Comment pages of popular posts are read far more often than written. Comments are ordered oldest first, so a new
 * comment only extends the last page; the pages are not evicted, a page may miss the newest comments for up to
 * {@code blog.cache.comments-ttl} (5 s).
 */
public class CachingCommentRepository implements CommentRepository {

    public record CommentRows(List<CommentEntity> rows) {
    }

    private final CommentRepository delegate;

    private final CacheReads cache;

    private final CacheSettings settings;

    public CachingCommentRepository(CommentRepository delegate, CacheReads cache, CacheSettings settings) {
        this.delegate = delegate;
        this.cache = cache;
        this.settings = settings;
    }

    @Override
    public CommentEntity save(CommentEntity entity) {
        return delegate.save(entity);
    }

    @Override
    public List<CommentEntity> findPage(Long postId, @Nullable CommentCursor after, int limit) {
        return cache.get(CacheKeys.comments(postId, after, limit), CommentRows.class, settings.commentsTtl(),
                        settings.commentsTtl(),
                        () -> Optional.of(new CommentRows(delegate.findPage(postId, after, limit))))
                .map(CommentRows::rows)
                .orElseGet(List::of);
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
