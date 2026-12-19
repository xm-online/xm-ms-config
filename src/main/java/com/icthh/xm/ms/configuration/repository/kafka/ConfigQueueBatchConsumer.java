package com.icthh.xm.ms.configuration.repository.kafka;

import com.icthh.xm.commons.config.client.config.XmConfigProperties;
import com.icthh.xm.ms.configuration.config.ApplicationProperties;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Reads config_queue and saves everything read within the window after the first message with one commit.
 * The offsets are committed after the batch is saved, or after it is sent to the dead letter topic.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ConfigQueueBatchConsumer implements ConsumerRebalanceListener {

    private static final Duration POLL_TIMEOUT = Duration.ofMillis(200);
    private static final String DEAD_LETTER_SUFFIX = "_dead_queue";

    private final ConfigQueueBatchProcessor processor;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ApplicationProperties applicationProperties;
    private final XmConfigProperties xmConfigProperties;

    private final List<ConsumerRecord<String, String>> batch = new ArrayList<>();
    private Consumer<String, String> consumer;
    private Instant batchStart;

    public void start(Consumer<String, String> kafkaConsumer) {
        new Thread(() -> run(kafkaConsumer), "config-queue-batch-consumer").start();
    }

    private void run(Consumer<String, String> kafkaConsumer) {
        subscribe(kafkaConsumer);
        while (true) {
            try {
                pollOnce();
            } catch (Exception e) {
                log.error("Error in config queue batch consumer", e);
            }
        }
    }

    void subscribe(Consumer<String, String> kafkaConsumer) {
        consumer = kafkaConsumer;
        consumer.subscribe(List.of(xmConfigProperties.getKafkaConfigQueue()), this);
    }

    void pollOnce() {
        if (batch.isEmpty()) {
            batchStart = Instant.now();
        }
        consumer.poll(POLL_TIMEOUT).forEach(batch::add);
        Instant batchEnd = batchStart.plus(applicationProperties.getConfigQueueBatchWindow());
        if (!batch.isEmpty() && !Instant.now().isBefore(batchEnd)) {
            saveBatch();
        }
    }

    @Override
    public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
        if (!batch.isEmpty()) {
            saveBatch();
        }
    }

    @Override
    public void onPartitionsLost(Collection<TopicPartition> partitions) {
        // the offsets can not be committed any more, the new owner of the partitions reads these records again
        batch.clear();
    }

    @Override
    public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
    }

    private void saveBatch() {
        List<ConsumerRecord<String, String>> records = List.copyOf(batch);
        saveWithRetries(records);
        batch.clear();
        consumer.commitSync();
        log.info("Config queue batch of {} records is committed", records.size());
    }

    @SneakyThrows
    private void saveWithRetries(List<ConsumerRecord<String, String>> records) {
        ApplicationProperties.Retry retry = applicationProperties.getConfigQueueRetry();
        long delay = retry.getDelay();
        for (int attempt = 1; ; attempt++) {
            try {
                processor.process(records);
                return;
            } catch (Exception e) {
                if (attempt >= retry.getMaxAttempts()) {
                    sendToDeadLetter(records, e);
                    return;
                }
                log.error("Config queue batch of {} records failed, attempt {} of {}, next attempt in {} ms",
                    records.size(), attempt, retry.getMaxAttempts(), delay, e);
                Thread.sleep(delay);
                delay *= retry.getMultiplier();
            }
        }
    }

    private void sendToDeadLetter(List<ConsumerRecord<String, String>> records, Exception error) {
        String topic = xmConfigProperties.getKafkaConfigQueue() + DEAD_LETTER_SUFFIX;
        var recoverer = new DeadLetterPublishingRecoverer(kafkaTemplate, (record, e) -> new TopicPartition(topic, -1));
        records.forEach(record -> recoverer.accept(record, error));
        log.error("Config queue batch of {} records is sent to the dead letter topic {}", records.size(), topic, error);
    }
}
