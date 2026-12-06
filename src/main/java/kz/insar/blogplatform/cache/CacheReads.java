package kz.insar.blogplatform.cache;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Where a cached read meets the database transaction of the service.
 * <p>
 * The read methods of the service run in a read-only transaction (it routes them to the replica, SIS #3). Once the
 * first query takes a connection, the transaction keeps it until the method returns, so on a miss the cache would
 * talk to Redis (the read of the next key, the write of the loaded value) while holding a pool connection. When Redis
 * is slow every such call holds the connection up to the Redis timeout, the pool of 10 runs out and requests fail
 * after the 2 s connection timeout. That is what the first K1 run measured: slower than K0 without a cache.
 * <p>
 * So:
 * <ul>
 *     <li>in a read-only transaction (or none) a miss queries the database in its own short read-only transaction:
 *     the connection goes back to the pool before the value is written to Redis, and the method's own transaction
 *     never takes one (the LazyConnectionDataSourceProxy gets a connection only for a statement);</li>
 *     <li>in a write transaction the cache is skipped: the connection is held anyway, and a write should see the
 *     current row, not a cached copy.</li>
 * </ul>
 */
public class CacheReads {

    private final TwoLevelCache cache;

    private final TransactionTemplate ownReadTransaction;

    public CacheReads(TwoLevelCache cache, PlatformTransactionManager transactions) {
        this.cache = cache;
        this.ownReadTransaction = new TransactionTemplate(transactions);
        this.ownReadTransaction.setReadOnly(true);
        this.ownReadTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    static boolean inWriteTransaction() {
        return TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly();
    }

    public <T> Optional<T> get(String key, Class<T> type, Duration ttl, Duration missingTtl,
                               Supplier<Optional<T>> database) {
        if (inWriteTransaction()) {
            return database.get();
        }
        return cache.get(key, type, ttl, missingTtl, () -> query(database));
    }

    private <T> Optional<T> query(Supplier<Optional<T>> database) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return database.get();
        }
        return ownReadTransaction.execute(status -> database.get());
    }

    public void evict(String key) {
        cache.evict(key);
    }
}
