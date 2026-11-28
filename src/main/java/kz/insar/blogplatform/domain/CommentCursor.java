package kz.insar.blogplatform.domain;

import lombok.Builder;
import lombok.Data;
import lombok.NonNull;

import java.time.Instant;

/**
 * Keyset position in the comments of a post: the (created_at, id) of the last comment of the previous page.
 */
@Data
@Builder(toBuilder = true)
public class CommentCursor {
    @NonNull
    private final Instant createdAt;
    @NonNull
    private final CommentId id;

    public static CommentCursor of(Comment comment) {
        return new CommentCursor(comment.getCreatedAt(), comment.getId());
    }

}
