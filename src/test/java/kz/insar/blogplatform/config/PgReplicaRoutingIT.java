package kz.insar.blogplatform.config;

import kz.insar.blogplatform.domain.PostCreate;
import kz.insar.blogplatform.domain.PostId;
import kz.insar.blogplatform.domain.UserId;
import kz.insar.blogplatform.domain.exceptions.ObjectNotFoundException;
import kz.insar.blogplatform.helpers.PgContainer;
import kz.insar.blogplatform.services.PostService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Where PgConfig sends each transaction when blog.db.replica-url is set (stage S4).
 * The "replica" here is a second, independent database, not a streaming copy: a row written only to the primary
 * is invisible there, so a read that finds it or does not find it shows which database answered.
 */
@SpringBootTest
@ActiveProfiles("pg")
public class PgReplicaRoutingIT {

    static final PostgreSQLContainer PRIMARY = PgContainer.start();
    static final PostgreSQLContainer REPLICA = PgContainer.start();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        PgContainer.register(registry, PRIMARY);
        registry.add("blog.db.replica-url", REPLICA::getJdbcUrl);
    }

    @AfterAll
    static void stop() {
        PRIMARY.stop();
        REPLICA.stop();
    }

    @Autowired
    private PostService postService;

    private static JdbcClient direct(PostgreSQLContainer container) {
        return JdbcClient.create(new DriverManagerDataSource(container.getJdbcUrl(), container.getUsername(),
                container.getPassword()));
    }

    @Test
    void testReadOnlyTransactions_ShouldGoToReplicaAndWritesToPrimary() {
        //when: a write (read-write transaction)
        var post = postService.createPost(PostCreate.builder().author(UserId.of("u1")).text("hello").build(), "k1");
        long id = post.getId().getId();
        //then: the row is on the primary only, and getPost (read-only transaction) asks the replica
        assertEquals(1, direct(PRIMARY).sql("SELECT count(*) FROM posts WHERE id = ?").param(id)
                .query(Long.class).single());
        assertThrows(ObjectNotFoundException.class, () -> postService.getPost(PostId.of(id)));

        //when: the same row appears on the replica (as streaming replication would bring it)
        direct(REPLICA).sql("INSERT INTO posts (id, author_id, text, created_at) VALUES (?, ?, ?, ?)")
                .params(id, "u1", "hello", post.getCreatedAt().atOffset(ZoneOffset.UTC))
                .update();
        //then: the read finds it
        assertEquals(post, postService.getPost(PostId.of(id)));

        //when: likePost reads the post inside its read-write transaction
        var liked = postService.likePost(PostId.of(id), UserId.of("u2"));
        //then: it was served by the primary: the like and the counter are there, not on the replica
        assertEquals(1, liked.getLikeCount());
        assertEquals(1, direct(PRIMARY).sql("SELECT like_count FROM posts WHERE id = ?").param(id)
                .query(Long.class).single());
        assertEquals(0, direct(REPLICA).sql("SELECT like_count FROM posts WHERE id = ?").param(id)
                .query(Long.class).single());
    }
}
