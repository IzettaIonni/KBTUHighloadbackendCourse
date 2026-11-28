package kz.insar.blogplatform.repositories;

import kz.insar.blogplatform.repositories.entities.IdempotencyRecordEntity;

import java.time.Instant;

/**
 * Idempotency keys of one user. The key is the pair (userId, key): two users may use the same key.
 */
public interface IdempotencyRepository {
    /**
     * Atomic check-and-insert. A concurrent request with the same key waits until the first one is finished:
     * in memory through the response future, in Postgres on the primary key until the first transaction ends.
     *
     * @param responseType type of the saved response, needed to read it back from the database
     * @return the existing record, or null if the given record was stored
     */
    IdempotencyRecordEntity putIfAbsent(String userId, String key, IdempotencyRecordEntity entity,
                                        Class<?> responseType);

    /**
     * Saves the response of the first request, so a repeated request gets the same response.
     */
    void saveResponse(String userId, String key, IdempotencyRecordEntity entity, Object response);

    void remove(String userId, String key, IdempotencyRecordEntity entity);

    void deleteExpired(Instant now);

    long count();

    void deleteAll();
}
