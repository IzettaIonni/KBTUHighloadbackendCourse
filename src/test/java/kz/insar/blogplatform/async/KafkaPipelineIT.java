package kz.insar.blogplatform.async;

import kz.insar.blogplatform.domain.UserId;
import kz.insar.blogplatform.helpers.BlogPlatformServiceHelper;
import kz.insar.blogplatform.helpers.PgContainer;
import kz.insar.blogplatform.services.PostService;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The whole asynchronous path with a real broker: likes go request → Kafka → consumer → Postgres, comment counters go
 * request → outbox (same transaction) → relay → Kafka → consumer. Redelivered events are applied once.
 */
@SpringBootTest
@ActiveProfiles("pg")
@DirtiesContext
class KafkaPipelineIT {

    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.2.2");

    static {
        KAFKA.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        PgContainer.register(registry, PgContainer.SHARED);
        registry.add("blog.kafka.bootstrap", KAFKA::getBootstrapServers);
        registry.add("blog.kafka.likes", () -> "async");
        registry.add("blog.kafka.comments", () -> "outbox");
        registry.add("blog.kafka.consumers", () -> "true");
        registry.add("blog.kafka.partitions", () -> "2");
        registry.add("blog.kafka.consumer-threads", () -> "1");
        registry.add("blog.kafka.send-timeout", () -> "5s");
    }

    @Autowired
    private PostService postService;
    @Autowired
    private BlogPlatformServiceHelper helper;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private Producer<String, String> producer;

    private final JsonMapper json = JsonMapper.builder().build();

    @BeforeEach
    void setUp() {
        helper.cleanUp();
    }

    @AfterEach
    void tearDown() {
        helper.cleanUp();
    }

    private long column(String column, long postId) {
        return jdbc.sql("SELECT " + column + " FROM posts WHERE id = ?").param(postId).query(Long.class).single();
    }

    private void awaitColumn(String column, long postId, long expected) {
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100))
                .until(() -> column(column, postId) == expected);
    }

    @Test
    void testLikes_ShouldBeAppliedByConsumerOnce() throws Exception {
        var post = helper.createRandomPost();
        long id = post.getId().getId();

        assertTrue(postService.likesAreAsync());
        postService.likePost(post.getId(), UserId.of("alice"));
        postService.likePost(post.getId(), UserId.of("bob"));
        postService.likePost(post.getId(), UserId.of("alice"));   // the same user again: still one like
        awaitColumn("like_count", id, 2);

        // at-least-once: the broker delivers an event a second time
        var again = new LikeEvent(UUID.randomUUID(), id, "bob", Instant.now());
        producer.send(new ProducerRecord<>(Topics.LIKES, String.valueOf(id), json.writeValueAsString(again))).get();
        var marker = helper.createRandomPost();
        postService.likePost(marker.getId(), UserId.of("carol"));
        awaitColumn("like_count", marker.getId().getId(), 1);   // the consumer has passed the duplicate

        assertEquals(2, column("like_count", id));
        assertEquals(2, jdbc.sql("SELECT count(*) FROM likes WHERE post_id = ?").param(id).query(Long.class).single());
    }

    @Test
    void testCommentCount_ShouldGoThroughOutboxAndCountDuplicatesOnce() throws Exception {
        var post = helper.createRandomPost();
        long id = post.getId().getId();

        var comments = helper.createComments(post, 3);
        awaitColumn("comment_count", id, 3);
        await().atMost(Duration.ofSeconds(30))
                .until(() -> jdbc.sql("SELECT count(*) FROM outbox").query(Long.class).single() == 0);

        // the same event twice (relay crashed after the send, before deleting the row): counted once
        var event = new CommentAddedEvent(UUID.randomUUID(), id, comments.getFirst().getId().getId(), Instant.now());
        var payload = json.writeValueAsString(event);
        producer.send(new ProducerRecord<>(Topics.COMMENTS, String.valueOf(id), payload)).get();
        producer.send(new ProducerRecord<>(Topics.COMMENTS, String.valueOf(id), payload)).get();
        awaitColumn("comment_count", id, 4);

        // a later event is applied, so both copies above have been consumed
        helper.createComments(post, 1);
        awaitColumn("comment_count", id, 5);
        assertEquals(4, helper.countComments());
    }
}
