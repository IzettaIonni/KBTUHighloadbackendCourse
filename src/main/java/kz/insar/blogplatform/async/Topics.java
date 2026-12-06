package kz.insar.blogplatform.async;

/**
 * Kafka topics. The key of every event is the post id: all events of one post land in one partition, so one
 * consumer applies them in order, and consumers of different partitions never update the same post.
 */
public final class Topics {

    /**
     * A user liked a post (written by the API, likes are not in the database yet).
     */
    public static final String LIKES = "blog.likes";

    /**
     * A comment was added (written through the outbox, the comment is already in the database).
     */
    public static final String COMMENTS = "blog.comment-events";

    /**
     * Events that failed even one by one after retries end up in &lt;topic&gt;.dlq for a human to look at,
     * instead of blocking their partition forever.
     */
    public static String dlq(String topic) {
        return topic + ".dlq";
    }

    private Topics() {
    }
}
