package kz.insar.blogplatform.repositories.impl;

import kz.insar.blogplatform.repositories.IdempotencyRepository;
import kz.insar.blogplatform.repositories.entities.IdempotencyRecordEntity;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;

import static kz.insar.blogplatform.repositories.impl.PgTime.fromDb;
import static kz.insar.blogplatform.repositories.impl.PgTime.toDb;

/**
 * Table idempotency_keys, primary key (user_id, key). Called inside the transaction of createPost / createComment.
 * <p>
 * Concurrent requests with the same key: the first INSERT takes the key; the INSERT of a second transaction
 * with the same key waits on the primary key until the first transaction ends. If the first commits, the second
 * gets a conflict and reads the committed row with the saved response; if the first rolls back, the second
 * INSERT succeeds and the second request runs. So the action runs once, the same as with the future in memory.
 */
@Repository
@Profile("pg")
public class PgIdempotencyRepository implements IdempotencyRepository {

    private final JdbcClient jdbc;

    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    public PgIdempotencyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public IdempotencyRecordEntity putIfAbsent(String userId, String key, IdempotencyRecordEntity entity,
                                               Class<?> responseType) {
        while (true) {
            int inserted = jdbc.sql("INSERT INTO idempotency_keys (user_id, key, request_hash, expires_at)"
                            + " VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING")
                    .params(userId, key, entity.getRequestHash(), toDb(entity.getExpiresAt()))
                    .update();
            if (inserted == 1) {
                return null;
            }
            var existing = jdbc.sql("SELECT request_hash, response, expires_at FROM idempotency_keys"
                            + " WHERE user_id = ? AND key = ?")
                    .params(userId, key)
                    .query((rs, rowNum) -> toRecord(rs, responseType))
                    .optional();
            if (existing.isPresent()) {
                return existing.get();
            }
            // the conflicting row was deleted between the two statements (expired key): try to insert again
        }
    }

    private IdempotencyRecordEntity toRecord(ResultSet rs, Class<?> responseType) throws SQLException {
        var json = rs.getString("response");
        if (json == null) {
            // cannot happen: the key and its response are written in one transaction,
            // and other transactions see the row only after the commit
            throw new IllegalStateException("idempotency key without a response");
        }
        return IdempotencyRecordEntity.builder()
                .requestHash(rs.getString("request_hash"))
                .response(CompletableFuture.completedFuture(jsonMapper.readValue(json, responseType)))
                .expiresAt(fromDb(rs, "expires_at"))
                .build();
    }

    @Override
    public void saveResponse(String userId, String key, IdempotencyRecordEntity entity, Object response) {
        jdbc.sql("UPDATE idempotency_keys SET response = ?::jsonb WHERE user_id = ? AND key = ?")
                .params(jsonMapper.writeValueAsString(response), userId, key)
                .update();
    }

    /**
     * Removes only this record (same expires_at), like ConcurrentHashMap.remove(key, value).
     */
    @Override
    public void remove(String userId, String key, IdempotencyRecordEntity entity) {
        jdbc.sql("DELETE FROM idempotency_keys WHERE user_id = ? AND key = ? AND expires_at = ?")
                .params(userId, key, toDb(entity.getExpiresAt()))
                .update();
    }

    /**
     * Runs once an hour (IdempotencyServiceImpl); a sequential scan of this small table is fine for that.
     */
    @Override
    public void deleteExpired(Instant now) {
        jdbc.sql("DELETE FROM idempotency_keys WHERE expires_at <= ?")
                .params(toDb(now))
                .update();
    }

    @Override
    public long count() {
        return jdbc.sql("SELECT count(*) FROM idempotency_keys").query(Long.class).single();
    }

    @Override
    public void deleteAll() {
        jdbc.sql("TRUNCATE idempotency_keys").update();
    }
}
