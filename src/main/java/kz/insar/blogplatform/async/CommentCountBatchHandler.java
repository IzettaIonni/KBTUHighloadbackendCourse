package kz.insar.blogplatform.async;

import kz.insar.blogplatform.cache.CacheKeys;
import kz.insar.blogplatform.cache.TwoLevelCache;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.lang.Nullable;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Idempotent consumer of {@link CommentAddedEvent}: "comment_count + 1" is not idempotent by itself, so in one
 * transaction the event ids are inserted into processed_events and only the ids that were NOT there yet are counted.
 * A repeated delivery (relay sent a row twice, or the offsets were not committed) inserts nothing and counts nothing.
 */
public class CommentCountBatchHandler implements BatchHandler {

    private final JdbcClient jdbc;

    private final TransactionTemplate transaction;

    private final JsonMapper jsonMapper;

    @Nullable
    private final TwoLevelCache cache;

    public CommentCountBatchHandler(JdbcClient jdbc, TransactionTemplate transaction, JsonMapper jsonMapper,
                                    @Nullable TwoLevelCache cache) {
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.jsonMapper = jsonMapper;
        this.cache = cache;
    }

    @Override
    public void handle(List<ConsumerRecord<String, String>> records) {
        Map<UUID, Long> postOfEvent = new HashMap<>();
        for (var record : records) {
            var event = jsonMapper.readValue(record.value(), CommentAddedEvent.class);
            postOfEvent.put(event.eventId(), event.postId());
        }
        var eventIds = postOfEvent.keySet().stream().map(UUID::toString).toArray(String[]::new);
        transaction.executeWithoutResult(status -> {
            List<String> fresh = jdbc.sql("INSERT INTO processed_events (event_id)"
                            + " SELECT unnest(?::text[])::uuid ON CONFLICT DO NOTHING RETURNING event_id::text")
                    .param(eventIds)
                    .query(String.class)
                    .list();
            var delta = LikeBatchHandler.countPerPost(
                    fresh.stream().map(id -> postOfEvent.get(UUID.fromString(id))).toList());
            if (delta.isEmpty()) {
                return;
            }
            CounterUpdates.add(jdbc, "comment_count", delta);
            if (cache != null) {
                delta.keySet().forEach(id -> cache.evict(CacheKeys.post(id)));
            }
        });
    }
}
