package kz.insar.blogplatform.repositories.impl;

import kz.insar.blogplatform.repositories.IdempotencyRepository;
import kz.insar.blogplatform.repositories.entities.IdempotencyRecordEntity;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;

@Repository
@Profile("!pg")
public class InMemoryIdempotencyRepository implements IdempotencyRepository {

    private record Key(String userId, String key) {
    }

    private final ConcurrentHashMap<Key, IdempotencyRecordEntity> records = new ConcurrentHashMap<>();

    /**
     * The response stays in memory as an object, so the type is not needed here.
     */
    @Override
    public IdempotencyRecordEntity putIfAbsent(String userId, String key, IdempotencyRecordEntity entity,
                                               Class<?> responseType) {
        return records.putIfAbsent(new Key(userId, key), entity);
    }

    /**
     * Completing the future wakes up concurrent requests with the same key that wait for it.
     */
    @Override
    public void saveResponse(String userId, String key, IdempotencyRecordEntity entity, Object response) {
        entity.getResponse().complete(response);
    }

    @Override
    public void remove(String userId, String key, IdempotencyRecordEntity entity) {
        records.remove(new Key(userId, key), entity);
    }

    @Override
    public void deleteExpired(Instant now) {
        records.values().removeIf(entity -> entity.isExpired(now));
    }

    @Override
    public long count() {
        return records.size();
    }

    @Override
    public void deleteAll() {
        records.clear();
    }
}
