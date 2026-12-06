package kz.insar.blogplatform.services;

import kz.insar.blogplatform.domain.*;
import org.springframework.lang.Nullable;

/**
 * Base of the decorators of SIS #4 (rate limiter, bulkhead, asynchronous likes): forwards everything, a decorator
 * overrides only what it changes.
 */
public abstract class DelegatingPostService implements PostService {

    protected final PostService delegate;

    protected DelegatingPostService(PostService delegate) {
        this.delegate = delegate;
    }

    @Override
    public Post createPost(PostCreate request, @Nullable String idempotencyKey) {
        return delegate.createPost(request, idempotencyKey);
    }

    @Override
    public Post getPost(PostId id) {
        return delegate.getPost(id);
    }

    @Override
    public PostPage listPosts(PostPageParams params) {
        return delegate.listPosts(params);
    }

    @Override
    public Comment createComment(CommentCreate request, @Nullable String idempotencyKey) {
        return delegate.createComment(request, idempotencyKey);
    }

    @Override
    public CommentPage listComments(PostId postId, CommentPageParams params) {
        return delegate.listComments(postId, params);
    }

    @Override
    public Post likePost(PostId id, UserId user) {
        return delegate.likePost(id, user);
    }

    @Override
    public boolean likesAreAsync() {
        return delegate.likesAreAsync();
    }
}
