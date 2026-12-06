package kz.insar.blogplatform.resilience;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.ratelimiter.RateLimiter;
import kz.insar.blogplatform.domain.*;
import kz.insar.blogplatform.services.DelegatingPostService;
import kz.insar.blogplatform.services.PostService;
import org.springframework.lang.Nullable;

import java.util.function.Supplier;

/**
 * Puts a rate limiter and/or a bulkhead in front of the three writes; reads pass untouched.
 * ServiceChainConfig uses it twice: the rate limiter outermost (a rejected request costs nothing), the bulkhead
 * innermost, right before the database (an asynchronous like that never reaches the database takes no slot).
 * <p>
 * Rejections: rate limiter → RequestNotPermitted → 429, bulkhead → BulkheadFullException → 503 (PostController).
 */
public class GuardedPostService extends DelegatingPostService {

    @Nullable
    private final RateLimiter rateLimiter;

    @Nullable
    private final Bulkhead bulkhead;

    public GuardedPostService(PostService delegate, @Nullable RateLimiter rateLimiter, @Nullable Bulkhead bulkhead) {
        super(delegate);
        this.rateLimiter = rateLimiter;
        this.bulkhead = bulkhead;
    }

    @Override
    public Post createPost(PostCreate request, @Nullable String idempotencyKey) {
        return guard(() -> delegate.createPost(request, idempotencyKey));
    }

    @Override
    public Comment createComment(CommentCreate request, @Nullable String idempotencyKey) {
        return guard(() -> delegate.createComment(request, idempotencyKey));
    }

    @Override
    public Post likePost(PostId id, UserId user) {
        return guard(() -> delegate.likePost(id, user));
    }

    private <T> T guard(Supplier<T> write) {
        Supplier<T> call = write;
        if (bulkhead != null) {
            call = Bulkhead.decorateSupplier(bulkhead, call);
        }
        if (rateLimiter != null) {
            call = RateLimiter.decorateSupplier(rateLimiter, call);
        }
        return call.get();
    }
}
