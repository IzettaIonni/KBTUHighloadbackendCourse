package kz.insar.blogplatform.async;

import java.time.Instant;
import java.util.UUID;

/**
 * Topic {@link Topics#LIKES}. The like itself is idempotent in the database (primary key (post_id, user_id)),
 * the event id is for tracing and the dead letter queue.
 */
public record LikeEvent(UUID eventId, long postId, String userId, Instant at) {
}
