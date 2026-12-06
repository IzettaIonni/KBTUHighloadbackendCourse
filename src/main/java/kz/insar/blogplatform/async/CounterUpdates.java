package kz.insar.blogplatform.async;

import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.Map;

/**
 * Adds per-post deltas to a counter column of posts in one statement.
 */
final class CounterUpdates {

    private CounterUpdates() {
    }

    /**
     * @param column like_count or comment_count (a constant of the caller, never user input)
     * @param delta  post id → how much to add, in ascending order of the id
     */
    static void add(JdbcClient jdbc, String column, Map<Long, Long> delta) {
        var ids = delta.keySet().toArray(Long[]::new);
        var amounts = delta.values().toArray(Long[]::new);
        jdbc.sql("UPDATE posts p SET " + column + " = p." + column + " + d.n"
                        + " FROM unnest(?::bigint[], ?::bigint[]) AS d(id, n) WHERE p.id = d.id")
                .param(ids)
                .param(amounts)
                .update();
    }
}
