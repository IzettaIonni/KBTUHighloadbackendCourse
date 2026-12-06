package kz.insar.blogplatform.async;

import kz.insar.blogplatform.cache.CacheKeys;
import kz.insar.blogplatform.cache.TwoLevelCache;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.lang.Nullable;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Applies a batch of likes with two statements instead of 2 per like:
 * <pre>
 *   INSERT INTO likes ... SELECT FROM unnest(post_ids, user_ids) ON CONFLICT DO NOTHING RETURNING post_id
 *   UPDATE posts SET like_count = like_count + n  (n = new likes of that post in the batch)
 * </pre>
 * Idempotent without extra bookkeeping: a like delivered twice conflicts on the primary key (post_id, user_id),
 * is not RETURNed and so is not counted again.
 * <p>
 * The gain against the synchronous like: the request no longer waits for the row lock of a popular post (all likes
 * of a post queue on that one row); here one UPDATE per post per batch adds all its likes at once.
 */
public class LikeBatchHandler implements BatchHandler {

    private final JdbcClient jdbc;

    private final TransactionTemplate transaction;

    private final JsonMapper jsonMapper;

    @Nullable
    private final TwoLevelCache cache;

    public LikeBatchHandler(JdbcClient jdbc, TransactionTemplate transaction, JsonMapper jsonMapper,
                            @Nullable TwoLevelCache cache) {
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.jsonMapper = jsonMapper;
        this.cache = cache;
    }

    @Override
    public void handle(List<ConsumerRecord<String, String>> records) {
        var postIds = new Long[records.size()];
        var userIds = new String[records.size()];
        for (int i = 0; i < records.size(); i++) {
            var event = jsonMapper.readValue(records.get(i).value(), LikeEvent.class);
            postIds[i] = event.postId();
            userIds[i] = event.userId();
        }
        transaction.executeWithoutResult(status -> {
            List<Long> liked = jdbc.sql("INSERT INTO likes (post_id, user_id)"
                            + " SELECT * FROM unnest(?::bigint[], ?::text[])"
                            + " ON CONFLICT DO NOTHING RETURNING post_id")
                    .param(postIds)
                    .param(userIds)
                    .query(Long.class)
                    .list();
            var delta = countPerPost(liked);
            if (delta.isEmpty()) {
                return;
            }
            CounterUpdates.add(jdbc, "like_count", delta);
            if (cache != null) {
                delta.keySet().forEach(id -> cache.evict(CacheKeys.post(id)));   // after the commit
            }
        });
    }

    static Map<Long, Long> countPerPost(List<Long> postIds) {
        // sorted: every transaction locks the post rows in the same order (fewer deadlocks with the comment consumer)
        Map<Long, Long> delta = new TreeMap<>();
        postIds.forEach(id -> delta.merge(id, 1L, Long::sum));
        return delta;
    }
}
