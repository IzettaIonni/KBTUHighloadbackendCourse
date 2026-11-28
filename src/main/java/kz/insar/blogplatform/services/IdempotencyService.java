package kz.insar.blogplatform.services;

import kz.insar.blogplatform.domain.UserId;
import org.springframework.lang.Nullable;

import java.util.function.Supplier;

public interface IdempotencyService {
    /**
     * Runs the action once per (user, key). Same key and same request hash returns the saved response,
     * same key and another hash throws IdempotencyKeyReuseException. Without a key the action just runs.
     * In Postgres it must run inside the transaction of the action: the key, the new row and the response
     * are committed together or not at all.
     *
     * @param responseType type of the action result, used to read the saved response back from the database
     */
    <T> T execute(UserId user, @Nullable String key, String requestHash, Class<T> responseType, Supplier<T> action);

    void deleteExpired();

}
