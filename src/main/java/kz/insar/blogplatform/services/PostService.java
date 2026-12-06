package kz.insar.blogplatform.services;

import kz.insar.blogplatform.domain.*;
import org.springframework.lang.Nullable;

public interface PostService {
    Post createPost(PostCreate request, @Nullable String idempotencyKey);

    Post getPost(PostId id);

    PostPage listPosts(PostPageParams params);

    Comment createComment(CommentCreate request, @Nullable String idempotencyKey);

    /**
     * Comments of a post, oldest first, keyset pagination like the feed.
     */
    CommentPage listComments(PostId postId, CommentPageParams params);

    /**
     * Synchronous: the returned post already counts the like. Asynchronous ({@link #likesAreAsync()}): the like is
     * accepted (durably in Kafka) and counted within a moment; the returned post is its state before the like.
     */
    Post likePost(PostId id, UserId user);

    /**
     * True when likePost only accepts the like (the controller answers 202 Accepted instead of 200).
     */
    default boolean likesAreAsync() {
        return false;
    }

}
