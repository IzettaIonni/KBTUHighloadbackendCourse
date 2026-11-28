package kz.insar.blogplatform.repositories;

import kz.insar.blogplatform.domain.CommentCursor;
import kz.insar.blogplatform.repositories.entities.CommentEntity;
import org.springframework.lang.Nullable;

import java.util.List;

public interface CommentRepository {
    /**
     * Stores a new comment and assigns its id.
     */
    CommentEntity save(CommentEntity entity);

    /**
     * Comments of one post, oldest first, ordered by (created_at, id); returns comments strictly after the cursor.
     */
    List<CommentEntity> findPage(Long postId, @Nullable CommentCursor after, int limit);

    long count();

    void deleteAll();
}
