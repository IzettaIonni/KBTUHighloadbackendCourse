package kz.insar.blogplatform.repositories.impl;

import kz.insar.blogplatform.domain.*;
import kz.insar.blogplatform.domain.exceptions.ObjectNotFoundException;
import kz.insar.blogplatform.helpers.BlogPlatformServiceHelper;
import kz.insar.blogplatform.helpers.PgContainer;
import kz.insar.blogplatform.services.PostService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What only the database can get wrong: concurrent requests, transactions and rollback, JSON of the saved response.
 */
@SpringBootTest
@ActiveProfiles("pg")
@TestMethodOrder(MethodOrderer.Random.class)
public class PgStorageIT {

    static final int THREADS = 20;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        PgContainer.register(registry, PgContainer.SHARED);
    }

    @Autowired
    private PostService postService;
    @Autowired
    private BlogPlatformServiceHelper helper;
    @Autowired
    private JdbcClient jdbc;

    @BeforeEach
    void setUp() {
        helper.cleanUp();
    }

    @AfterEach
    void tearDown() {
        helper.cleanUp();
    }

    private long count(String sql, Object... params) {
        return jdbc.sql(sql).params(params).query(Long.class).single();
    }

    /**
     * Runs the call in THREADS threads at the same moment and returns all results.
     */
    private <T> List<T> concurrently(IntFunction<T> call) throws Exception {
        var executor = Executors.newFixedThreadPool(THREADS);
        var start = new CountDownLatch(1);
        List<Future<T>> futures = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            int n = i;
            futures.add(executor.submit(() -> {
                start.await();
                return call.apply(n);
            }));
        }
        start.countDown();
        List<T> results = new ArrayList<>();
        for (var future : futures) {
            results.add(future.get(30, TimeUnit.SECONDS));
        }
        executor.shutdown();
        return results;
    }

    @Test
    void testCreatePost_ShouldCreateOneRowFor20ConcurrentRequestsWithOneKey() throws Exception {
        //when
        var posts = concurrently(n -> postService.createPost(
                PostCreate.builder().author(UserId.of("u1")).text("hello").build(), "k1"));
        //then
        assertEquals(1, new HashSet<>(posts.stream().map(Post::getId).toList()).size());
        assertEquals(1, count("SELECT count(*) FROM posts"));
        assertEquals(1, count("SELECT count(*) FROM idempotency_keys"));
    }

    @Test
    void testCreatePost_ShouldReplaySavedResponseFromDatabase() {
        //given
        var request = PostCreate.builder().author(UserId.of("u1")).text("hello").build();
        var first = postService.createPost(request, "k1");
        postService.likePost(first.getId(), UserId.of("u2"));
        //when
        var second = postService.createPost(request, "k1");
        //then: the response saved at creation (like_count 0), read back from JSONB, not the current row
        assertEquals(first, second);
        assertEquals(1, postService.getPost(first.getId()).getLikeCount());
    }

    @Test
    void testCreateComment_ShouldRollBackKeyIfPostDoesNotExist() {
        //when
        assertThrows(ObjectNotFoundException.class, () -> postService.createComment(CommentCreate.builder()
                .postId(PostId.of(999_999L))
                .author(UserId.of("u1"))
                .text("nice")
                .build(), "k1"));
        //then: the transaction rolled back, the key is free for a retry
        assertEquals(0, count("SELECT count(*) FROM idempotency_keys"));
        assertEquals(0, count("SELECT count(*) FROM comments"));
    }

    @Test
    void testCreateComment_ShouldIncrementCounterInSameTransaction() {
        var post = helper.createRandomPost();
        helper.createComments(post, 3);
        assertEquals(3, postService.getPost(post.getId()).getCommentCount());
        assertEquals(3, count("SELECT count(*) FROM comments WHERE post_id = ?", post.getId().getId()));
    }

    @Test
    void testLikePost_ShouldStoreOneRowPerUser() {
        var post = helper.createRandomPost();
        postService.likePost(post.getId(), UserId.of("u1"));
        var actual = postService.likePost(post.getId(), UserId.of("u1"));
        assertEquals(1, actual.getLikeCount());
        assertEquals(1, count("SELECT count(*) FROM likes WHERE post_id = ?", post.getId().getId()));
    }

    @Test
    void testLikePost_ShouldNotLoseConcurrentLikes() throws Exception {
        //given
        var post = helper.createRandomPost();
        //when: 20 users like the same post at the same moment
        concurrently(n -> postService.likePost(post.getId(), UserId.of("u" + n)));
        //then: like_count = like_count + 1 in the database does not lose updates
        assertEquals(THREADS, postService.getPost(post.getId()).getLikeCount());
        assertEquals(THREADS, count("SELECT count(*) FROM likes WHERE post_id = ?", post.getId().getId()));
    }
}
