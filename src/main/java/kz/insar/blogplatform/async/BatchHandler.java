package kz.insar.blogplatform.async;

import org.apache.kafka.clients.consumer.ConsumerRecord;

import java.util.List;

/**
 * Applies a batch of events in ONE database transaction. Must be idempotent: after a crash between the commit of
 * the transaction and the commit of the Kafka offsets the same batch comes again.
 */
public interface BatchHandler {

    void handle(List<ConsumerRecord<String, String>> records);
}
