package kz.insar.blogplatform.repositories.impl;

import kz.insar.blogplatform.domain.CommentCursor;
import kz.insar.blogplatform.repositories.CommentRepository;
import kz.insar.blogplatform.repositories.entities.CommentEntity;
import org.springframework.context.annotation.Profile;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Repository;

import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

@Repository
@Profile("!pg")
public class InMemoryCommentRepository implements CommentRepository {

    private static final Comparator<CommentEntity> OLDEST_FIRST = Comparator
            .comparing(CommentEntity::getCreatedAt)
            .thenComparing(CommentEntity::getCommentId);

    private final AtomicLong sequence = new AtomicLong();

    private final ConcurrentHashMap<Long, CommentEntity> comments = new ConcurrentHashMap<>();

    @Override
    public CommentEntity save(CommentEntity entity) {
        entity.setCommentId(sequence.incrementAndGet());
        comments.put(entity.getCommentId(), entity);
        return entity;
    }

    /**
     * Scans all comments: fine for tests, this is exactly what an index avoids in Postgres.
     */
    @Override
    public List<CommentEntity> findPage(Long postId, @Nullable CommentCursor after, int limit) {
        return comments.values().stream()
                .filter(comment -> comment.getPostId().equals(postId))
                .filter(comment -> after == null || isAfter(comment, after))
                .sorted(OLDEST_FIRST)
                .limit(limit)
                .toList();
    }

    private static boolean isAfter(CommentEntity comment, CommentCursor cursor) {
        int byTime = comment.getCreatedAt().compareTo(cursor.getCreatedAt());
        return byTime > 0 || (byTime == 0 && comment.getCommentId() > cursor.getId().getId());
    }

    @Override
    public long count() {
        return comments.size();
    }

    @Override
    public void deleteAll() {
        comments.clear();
    }
}
