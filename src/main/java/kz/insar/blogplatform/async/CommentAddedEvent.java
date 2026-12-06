package kz.insar.blogplatform.async;

import java.time.Instant;
import java.util.UUID;

/**
 * Topic {@link Topics#COMMENTS}: comment_count of the post must grow by one. Not idempotent by itself, so the
 * consumer records {@link #eventId} in processed_events in the same transaction (idempotent consumer).
 */
public record CommentAddedEvent(UUID eventId, long postId, long commentId, Instant at) {
}
