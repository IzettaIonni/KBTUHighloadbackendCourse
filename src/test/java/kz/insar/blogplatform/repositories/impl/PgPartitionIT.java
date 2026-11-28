package kz.insar.blogplatform.repositories.impl;

import kz.insar.blogplatform.domain.*;
import kz.insar.blogplatform.helpers.BlogPlatformServiceHelper;
import kz.insar.blogplatform.helpers.PgContainer;
import kz.insar.blogplatform.services.PostService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * db/partition.sql on a table with data, while the application is running: no comment is lost,
 * the same queries keep working, new ids continue the old sequence, and a query by post_id reads one partition.
 */
@SpringBootTest
@ActiveProfiles("pg")
public class PgPartitionIT {

    /**
     * Own container: this test changes the schema, the other tests run on the plain table.
     */
    static final PostgreSQLContainer POSTGRES = PgContainer.start();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        PgContainer.register(registry, POSTGRES);
    }

    @AfterAll
    static void stop() {
        POSTGRES.stop();
    }

    @Autowired
    private PostService postService;
    @Autowired
    private BlogPlatformServiceHelper helper;
    @Autowired
    private JdbcClient jdbc;

    private List<Comment> readAll(PostId postId) {
        List<Comment> result = new ArrayList<>();
        CommentCursor cursor = null;
        do {
            var page = postService.listComments(postId, CommentPageParams.builder().cursor(cursor).limit(20).build());
            result.addAll(page.getComments());
            cursor = page.getNextCursor();
        } while (cursor != null);
        return result;
    }

    @Test
    void testPartition_ShouldKeepCommentsAndQueries() throws Exception {
        //given
        var post = helper.createRandomPost();
        var other = helper.createRandomPost();
        var created = helper.createComments(post, 45);
        helper.createComments(other, 10);
        var before = readAll(post.getId());
        long lastId = created.get(created.size() - 1).getId().getId();
        //when: the same file the benchmark uses
        POSTGRES.copyFileToContainer(MountableFile.forHostPath("db/partition.sql"), "/tmp/partition.sql");
        var psql = POSTGRES.execInContainer("psql", "-v", "ON_ERROR_STOP=1", "-q",
                "-U", POSTGRES.getUsername(), "-d", POSTGRES.getDatabaseName(), "-f", "/tmp/partition.sql");
        //then
        assertEquals(0, psql.getExitCode(), psql.getStderr());
        assertEquals("p", jdbc.sql("SELECT relkind::text FROM pg_class WHERE relname = 'comments'")
                .query(String.class).single());
        assertEquals(55, helper.countComments());
        assertEquals(before, readAll(post.getId()));

        var comment = postService.createComment(CommentCreate.builder()
                .postId(post.getId())
                .author(UserId.of("u1"))
                .text("after partitioning")
                .build(), null);
        assertTrue(comment.getId().getId() > lastId, "the id sequence of the old table continues");
        assertEquals(46, postService.getPost(post.getId()).getCommentCount());

        // partition pruning: the plan names exactly one partition
        var plan = jdbc.sql("EXPLAIN SELECT id FROM comments WHERE post_id = " + post.getId().getId()
                        + " ORDER BY created_at, id LIMIT 21")
                .query(String.class).list();
        var partitions = plan.stream()
                .flatMap(line -> Pattern.compile("comments_p\\d").matcher(line).results().map(m -> m.group()))
                .distinct()
                .toList();
        assertEquals(1, partitions.size(), String.join("\n", plan));
    }
}
