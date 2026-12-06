package kz.insar.blogplatform.services.impl;

import kz.insar.blogplatform.repositories.PostRepository;
import kz.insar.blogplatform.repositories.entities.CommentEntity;
import kz.insar.blogplatform.services.CommentCounter;

/**
 * comment_count + 1 in the request transaction: the count is exact at once, but every comment of a popular post
 * waits for the row lock of that post.
 */
public class DirectCommentCounter implements CommentCounter {

    private final PostRepository postRepository;

    public DirectCommentCounter(PostRepository postRepository) {
        this.postRepository = postRepository;
    }

    @Override
    public void commentAdded(CommentEntity comment) {
        postRepository.incrementCommentCount(comment.getPostId());
    }
}
