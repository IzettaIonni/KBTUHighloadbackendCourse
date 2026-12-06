package kz.insar.blogplatform.cache;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisConnectionException;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SetArgs;
import io.lettuce.core.TimeoutOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.Nullable;

import java.time.Duration;
import java.util.function.Supplier;

/**
 * Redis through Lettuce: one connection per instance, shared by all request threads (Lettuce pipelines the
 * commands of concurrent threads over it, so a pool is not needed).
 * <p>
 * Failure handling, the "resilience" part of the cache:
 * <ul>
 *     <li>every command has a short timeout ({@code blog.cache.redis-timeout}): a slow Redis costs a request at
 *     most that much before it falls back to Postgres;</li>
 *     <li>connecting never happens on a request thread: a background thread connects (and retries every second
 *     while Redis is unreachable); until then every command is a miss at once. The first version connected
 *     lazily inside a {@code synchronized} block on the request thread with the command timeout as the handshake
 *     timeout: on a busy pod the handshake never fit into 50 ms, so the cache never connected, and all request
 *     threads queued on the lock behind the connecting one (K1 was slower than K0 even at 100 req/s).</li>
 *     <li>with a circuit breaker ({@code blog.resilience.enabled}) after a series of failures Redis is not called at
 *     all for a while: requests go straight to Postgres instead of each paying the timeout first, and Redis
 *     gets time to recover. Without it every request waits for the timeout while Redis is down.</li>
 * </ul>
 * Errors are never thrown to the caller: a read error is a miss, a failed write is skipped.
 */
@Slf4j
public class RedisRemoteCache implements RemoteCache, AutoCloseable {

    private final RedisClient client;

    @Nullable
    private volatile StatefulRedisConnection<String, String> connection;

    @Nullable
    private volatile RedisCommands<String, String> commands;

    private volatile boolean closed;

    @Nullable
    private final CircuitBreaker circuitBreaker;

    private final Counter errors;

    private final Counter rejected;

    public RedisRemoteCache(String url, Duration timeout, @Nullable CircuitBreaker circuitBreaker,
                            MeterRegistry registry) {
        var uri = RedisURI.create(url);
        // connecting (TCP + handshake) may take longer than a command, and it runs off the request path
        uri.setTimeout(CONNECT_TIMEOUT.compareTo(timeout) > 0 ? CONNECT_TIMEOUT : timeout);
        this.client = RedisClient.create(uri);
        this.client.setOptions(ClientOptions.builder()
                // while the connection is broken, fail commands at once instead of queueing them until the timeout
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                // the timeout of every command, separate from the connect timeout above
                .timeoutOptions(TimeoutOptions.enabled(timeout))
                .build());
        this.circuitBreaker = circuitBreaker;
        this.errors = Counter.builder("blog.cache.redis.errors").description("failed or timed out Redis commands")
                .register(registry);
        this.rejected = Counter.builder("blog.cache.redis.rejected")
                .description("Redis commands not sent because the circuit breaker is open").register(registry);
        Thread.ofVirtual().name("redis-connect").start(this::connectLoop);
    }

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);

    /**
     * Connects in the background, so the instance starts (and becomes ready) while Redis is down and no request
     * waits for a connection attempt. Once connected, Lettuce reconnects by itself after a broken connection.
     */
    private void connectLoop() {
        while (!closed && commands == null) {
            try {
                var newConnection = client.connect();
                connection = newConnection;
                commands = newConnection.sync();
                log.info("connected to Redis");
            } catch (RuntimeException e) {
                log.debug("cannot connect to Redis: {}", e.toString());
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException interrupted) {
                    return;
                }
            }
        }
    }

    @Override
    @Nullable
    public String get(String key) {
        return call(() -> commands().get(key));
    }

    @Override
    public void set(String key, String value, Duration ttl) {
        call(() -> commands().set(key, value, SetArgs.Builder.px(ttl.toMillis())));
    }

    @Override
    public void delete(String key) {
        call(() -> commands().del(key));
    }

    private RedisCommands<String, String> commands() {
        var current = commands;
        if (current == null) {
            throw new RedisConnectionException("not connected to Redis");
        }
        return current;
    }

    @Nullable
    private <T> T call(Supplier<T> command) {
        try {
            return circuitBreaker == null ? command.get() : circuitBreaker.executeSupplier(command);
        } catch (CallNotPermittedException e) {
            rejected.increment();
            return null;
        } catch (RuntimeException e) {
            // RedisCommandTimeoutException, RedisConnectionException, ...
            errors.increment();
            log.debug("redis command failed: {}", e.toString());
            return null;
        }
    }

    @Override
    public void close() {
        closed = true;
        var current = connection;
        if (current != null) {
            current.close();
        }
        client.shutdown();
    }
}
