package kz.insar.blogplatform.resilience;

import kz.insar.blogplatform.domain.*;
import kz.insar.blogplatform.services.PostService;
import org.springframework.lang.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A PostService for the decorator tests: counts the calls and can hold a write until released.
 */
public class RecordingPostService implements PostService {

    public final AtomicInteger writes = new AtomicInteger();
    public final AtomicInteger reads = new AtomicInteger();
    public final AtomicInteger likes = new AtomicInteger();
    public volatile CountDownLatch holdWrites;
    public final CountDownLatch writeStarted = new CountDownLatch(1);

    public static Post post(long id) {
        return Post.builder().id(PostId.of(id)).author(UserId.of("u1")).text("post").createdAt(Instant.EPOCH).build();
    }

    private void write() {
        writes.incrementAndGet();
        writeStarted.countDown();
        var hold = holdWrites;
        if (hold != null) {
            try {
                hold.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public Post createPost(PostCreate request, @Nullable String idempotencyKey) {
        write();
        return post(1);
    }

    @Override
    public Post getPost(PostId id) {
        reads.incrementAndGet();
        return post(id.getId());
    }

    @Override
    public PostPage listPosts(PostPageParams params) {
        reads.incrementAndGet();
        return PostPage.builder().posts(List.of()).build();
    }

    @Override
    public Comment createComment(CommentCreate request, @Nullable String idempotencyKey) {
        write();
        return null;
    }

    @Override
    public CommentPage listComments(PostId postId, CommentPageParams params) {
        reads.incrementAndGet();
        return CommentPage.builder().comments(List.of()).build();
    }

    @Override
    public Post likePost(PostId id, UserId user) {
        likes.incrementAndGet();
        write();
        return post(id.getId());
    }
}
