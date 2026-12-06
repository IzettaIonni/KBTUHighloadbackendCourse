package kz.insar.blogplatform.async;

import kz.insar.blogplatform.repositories.entities.CommentEntity;
import kz.insar.blogplatform.services.CommentCounter;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.UUID;

/**
 * Transactional outbox: the event goes into the outbox table in the request transaction, next to the comment.
 * Publishing to Kafka directly from the request would be a dual write: the transaction could commit and the send
 * fail (count lost) or the send succeed and the transaction roll back (a comment counted that does not exist).
 * Through the outbox both happen or neither; {@link OutboxRelay} moves the rows to Kafka afterwards.
 * <p>
 * Likes need no outbox: the like request writes nothing to the database, Kafka is its only write.
 */
public class OutboxCommentCounter implements CommentCounter {

    private final JdbcClient jdbc;

    private final JsonMapper jsonMapper;

    public OutboxCommentCounter(JdbcClient jdbc, JsonMapper jsonMapper) {
        this.jdbc = jdbc;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public void commentAdded(CommentEntity comment) {
        var event = new CommentAddedEvent(UUID.randomUUID(), comment.getPostId(), comment.getCommentId(), Instant.now());
        jdbc.sql("INSERT INTO outbox (topic, key, payload) VALUES (?, ?, ?::jsonb)")
                .params(Topics.COMMENTS, String.valueOf(comment.getPostId()), jsonMapper.writeValueAsString(event))
                .update();
    }
}
