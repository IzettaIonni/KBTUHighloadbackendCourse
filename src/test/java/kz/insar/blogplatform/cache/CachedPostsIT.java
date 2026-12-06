package kz.insar.blogplatform.cache;

import io.micrometer.core.instrument.MeterRegistry;
import kz.insar.blogplatform.domain.UserId;
import kz.insar.blogplatform.helpers.BlogPlatformServiceHelper;
import kz.insar.blogplatform.helpers.PgContainer;
import kz.insar.blogplatform.services.PostService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cache-aside with a real Redis: a read is served from the cache, and a write is visible at once because it evicts
 * the key after the commit.
 */
@SpringBootTest
@ActiveProfiles("pg")
@DirtiesContext
class CachedPostsIT {

    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:8.6-alpine").withExposedPorts(6379);

    static {
        REDIS.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        PgContainer.register(registry, PgContainer.SHARED);
        registry.add("blog.cache.enabled", () -> "true");
        registry.add("blog.cache.redis-url",
                () -> "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
        registry.add("blog.cache.redis-timeout", () -> "1s");
        registry.add("blog.cache.local", () -> "true");
    }

    @Autowired
    private PostService postService;
    @Autowired
    private BlogPlatformServiceHelper helper;
    @Autowired
    private MeterRegistry registry;
    @Autowired
    private DataSource dataSource;
    @Autowired
    private PlatformTransactionManager transactions;

    @BeforeEach
    void setUp() {
        helper.cleanUp();
    }

    @AfterEach
    void tearDown() {
        helper.cleanUp();
    }

    private double count(String level, String result) {
        var counter = registry.find("blog.cache.requests").tags("level", level, "result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void testGetPost_ShouldBeServedFromCacheAfterFirstRead() {
        var post = helper.createRandomPost();
        double loads = registry.get("blog.cache.loads").counter().count();

        for (int i = 0; i < 5; i++) {
            assertEquals(post.getId(), postService.getPost(post.getId()).getId());
        }

        assertEquals(loads + 1, registry.get("blog.cache.loads").counter().count(), "one database read");
        assertTrue(count("local", "hit") >= 4);
    }

    @Test
    void testLikeAndComment_ShouldBeVisibleImmediatelyDespiteCache() {
        var post = helper.createRandomPost();
        assertEquals(0, postService.getPost(post.getId()).getLikeCount());

        postService.likePost(post.getId(), UserId.of("alice"));
        postService.likePost(post.getId(), UserId.of("bob"));
        helper.createComments(post, 2);

        var fresh = postService.getPost(post.getId());
        assertEquals(2, fresh.getLikeCount());
        assertEquals(2, fresh.getCommentCount());
    }

    /**
     * Regression: a miss inside the read-only transaction of the service used to keep the pool connection while it
     * wrote the value to Redis and read the next key, so a slow Redis exhausted the pool (first K1 run). Now the
     * database query runs in its own transaction and the outer one holds no connection afterwards.
     */
    @Test
    void testReadMiss_ShouldNotHoldConnectionAfterDatabaseQuery() {
        var post = helper.createRandomPost();
        var pool = (HikariDataSource) ((LazyConnectionDataSourceProxy) dataSource).getTargetDataSource();
        var readOnly = new TransactionTemplate(transactions);
        readOnly.setReadOnly(true);

        int activeAfterMiss = readOnly.execute(status -> {
            postService.listComments(post.getId(), kz.insar.blogplatform.domain.CommentPageParams.builder()
                    .limit(20).build());
            return pool.getHikariPoolMXBean().getActiveConnections();
        });

        assertEquals(0, activeAfterMiss, "the read-only transaction still holds a connection");
    }
}
