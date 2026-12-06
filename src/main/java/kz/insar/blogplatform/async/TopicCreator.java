package kz.insar.blogplatform.async;

import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.errors.TopicExistsException;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Creates the topics (auto-creation is off on the broker, so the number of partitions is ours: it limits how many
 * consumers of a group can work in parallel). Runs in the background and retries every 5 s, so an instance
 * starts even when Kafka comes up later than it (normal in Kubernetes).
 */
@Slf4j
public class TopicCreator {

    private final String bootstrap;

    private final int partitions;

    private volatile boolean done;

    public TopicCreator(String bootstrap, int partitions) {
        this.bootstrap = bootstrap;
        this.partitions = partitions;
    }

    public void startInBackground() {
        Thread.ofVirtual().name("kafka-topic-creator").start(() -> {
            while (!done) {
                try {
                    createAll();
                    done = true;
                    log.info("kafka topics ready");
                } catch (Exception e) {
                    log.warn("kafka topics not created yet ({}), retry in 5 s", e.toString());
                    try {
                        Thread.sleep(5000);
                    } catch (InterruptedException interrupted) {
                        return;
                    }
                }
            }
        });
    }

    public boolean isDone() {
        return done;
    }

    void createAll() throws Exception {
        try (var admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap,
                AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 3000,
                AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 5000))) {
            var topics = List.of(
                    new NewTopic(Topics.LIKES, partitions, (short) 1),
                    new NewTopic(Topics.dlq(Topics.LIKES), 1, (short) 1),
                    new NewTopic(Topics.COMMENTS, partitions, (short) 1),
                    new NewTopic(Topics.dlq(Topics.COMMENTS), 1, (short) 1));
            var result = admin.createTopics(topics);
            for (var future : result.values().values()) {
                try {
                    future.get(10, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    if (!(e.getCause() instanceof TopicExistsException)) {
                        throw e;
                    }
                }
            }
        }
    }
}
