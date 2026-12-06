package kz.insar.blogplatform.resilience;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedBulkheadMetrics;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.github.resilience4j.micrometer.tagged.TaggedRateLimiterMetrics;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.lang.Nullable;

import java.time.Duration;

/**
 * The resilience patterns of SIS #4 in one place (Resilience4j), switched on together by
 * {@code blog.resilience.enabled}, so a stage can be measured with and without them:
 * <ul>
 *     <li><b>circuit breakers</b> around the optional dependencies, Redis and Kafka: after failures the dependency is
 *     skipped for {@link #OPEN_STATE} and the fallback (Postgres) is used at once;</li>
 *     <li><b>rate limiter</b> on writes: above {@code write-rate} per second the instance answers 429 instead of
 *     queueing work it cannot finish in time;</li>
 *     <li><b>bulkhead</b> on writes: at most {@code write-concurrency} writes run at once, fewer than the pool has
 *     connections, so slow writes (e.g. waiting for the row lock of a hot post) can never take all connections
 *     and starve the reads.</li>
 * </ul>
 * Metrics: resilience4j_circuitbreaker_state, resilience4j_ratelimiter_*, resilience4j_bulkhead_* in /actuator/prometheus.
 */
public class Resilience {

    static final Duration OPEN_STATE = Duration.ofSeconds(5);

    private final boolean enabled;

    private final CircuitBreakerRegistry circuitBreakers;

    @Nullable
    private final RateLimiter writeLimiter;

    @Nullable
    private final Bulkhead writeBulkhead;

    public Resilience(boolean enabled, int writeRate, int writeConcurrency, Duration writeWait, MeterRegistry registry) {
        this.enabled = enabled;
        this.circuitBreakers = CircuitBreakerRegistry.ofDefaults();
        TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(circuitBreakers).bindTo(registry);
        if (enabled) {
            var limiters = RateLimiterRegistry.of(RateLimiterConfig.custom()
                    .limitRefreshPeriod(Duration.ofSeconds(1))
                    .limitForPeriod(writeRate)
                    .timeoutDuration(Duration.ZERO)          // no waiting for a permit: answer 429 at once
                    .build());
            this.writeLimiter = limiters.rateLimiter("writes");
            TaggedRateLimiterMetrics.ofRateLimiterRegistry(limiters).bindTo(registry);

            var bulkheads = BulkheadRegistry.of(BulkheadConfig.custom()
                    .maxConcurrentCalls(writeConcurrency)
                    .maxWaitDuration(writeWait)
                    .build());
            this.writeBulkhead = bulkheads.bulkhead("writes");
            TaggedBulkheadMetrics.ofBulkheadRegistry(bulkheads).bindTo(registry);
        } else {
            this.writeLimiter = null;
            this.writeBulkhead = null;
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * A circuit breaker for a dependency, or null when the patterns are off.
     * Opens when, of the last 20 calls (at least 10), half failed or 80% were slower than {@code slowCall};
     * after {@link #OPEN_STATE} lets 3 trial calls through and closes if they succeed.
     */
    @Nullable
    public CircuitBreaker circuitBreaker(String name, Duration slowCall) {
        if (!enabled) {
            return null;
        }
        return circuitBreakers.circuitBreaker(name, CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(20)
                .minimumNumberOfCalls(10)
                .failureRateThreshold(50)
                .slowCallDurationThreshold(slowCall)
                .slowCallRateThreshold(80)
                .waitDurationInOpenState(OPEN_STATE)
                .permittedNumberOfCallsInHalfOpenState(3)
                .build());
    }

    @Nullable
    public RateLimiter writeLimiter() {
        return writeLimiter;
    }

    @Nullable
    public Bulkhead writeBulkhead() {
        return writeBulkhead;
    }
}
