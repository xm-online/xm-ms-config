package com.icthh.xm.ms.configuration.repository.kafka;

import com.icthh.xm.commons.config.client.config.XmConfigProperties;
import com.icthh.xm.ms.configuration.config.ApplicationProperties;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads config_queue in batches: everything read within the window after the first record of a batch
 * is saved with one commit. The offsets are committed only after the batch is saved, or after it is sent
 * to the dead letter topic when the first attempt and the retries failed.
 */
@Slf4j
@Component
public class ConfigQueueBatchConsumer {

    private static final Duration POLL_TIMEOUT = Duration.ofMillis(200);
    private static final Duration PAUSE_AFTER_POLL_ERROR = Duration.ofSeconds(1);
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(30);

    private final ConfigQueueBatchProcessor processor;
    private final ConfigQueueDeadLetterProducer deadLetterProducer;
    private final ApplicationProperties applicationProperties;
    private final XmConfigProperties xmConfigProperties;
    private final Clock clock;

    private final List<ConsumerRecord<String, String>> buffer = new ArrayList<>();
    private volatile Consumer<String, String> consumer;
    private Instant windowStart;
    private Instant nextAttemptAt;
    private int failedAttempts;
    private Throwable lastFailure;
    private volatile boolean running;
    private Thread thread;

    @Autowired
    public ConfigQueueBatchConsumer(ConfigQueueBatchProcessor processor,
                                    ConfigQueueDeadLetterProducer deadLetterProducer,
                                    ApplicationProperties applicationProperties,
                                    XmConfigProperties xmConfigProperties) {
        this(processor, deadLetterProducer, applicationProperties, xmConfigProperties, Clock.systemUTC());
    }

    ConfigQueueBatchConsumer(ConfigQueueBatchProcessor processor,
                             ConfigQueueDeadLetterProducer deadLetterProducer,
                             ApplicationProperties applicationProperties,
                             XmConfigProperties xmConfigProperties,
                             Clock clock) {
        this.processor = processor;
        this.deadLetterProducer = deadLetterProducer;
        this.applicationProperties = applicationProperties;
        this.xmConfigProperties = xmConfigProperties;
        this.clock = clock;
    }

    /**
     * Starts reading config_queue with the consumer in a thread of its own; the consumer must not
     * commit offsets automatically.
     * @param kafkaConsumer the consumer, used only by that thread and closed by it
     */
    public synchronized void start(Consumer<String, String> kafkaConsumer) {
        running = true;
        thread = new Thread(() -> run(kafkaConsumer), "config-queue-batch-consumer");
        thread.start();
    }

    /**
     * Stops reading after the current poll or save: a batch being saved is committed,
     * the records of an unsaved batch are not committed and will be read again.
     */
    @PreDestroy
    public synchronized void stop() {
        if (thread == null) {
            return;
        }
        running = false;
        try {
            thread.join(STOP_TIMEOUT.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        thread = null;
    }

    /**
     * The properties of the consumer to pass to {@link #start}: offsets are committed by this class only,
     * and a batch is saved without polling, so a long save must not remove the consumer from the group.
     * @param commonProperties the properties shared by the consumers of the service
     */
    public Map<String, Object> consumerProperties(Map<String, Object> commonProperties) {
        Map<String, Object> properties = new HashMap<>(commonProperties);
        properties.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        properties.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG,
            Math.toIntExact(applicationProperties.getConfigQueueBatch().getMaxPollInterval().toMillis()));
        return properties;
    }

    void subscribe(Consumer<String, String> kafkaConsumer) {
        this.consumer = kafkaConsumer;
        String topic = xmConfigProperties.getKafkaConfigQueue();
        kafkaConsumer.subscribe(List.of(topic), new BatchRebalanceListener());
        log.info("Config queue batch consumer subscribed to topic {}, window {}", topic, window());
    }

    void pollOnce() {
        consumer.poll(POLL_TIMEOUT).forEach(buffer::add);
        if (buffer.isEmpty()) {
            return;
        }
        Instant now = clock.instant();
        if (windowStart == null) {
            windowStart = now;
        }
        Instant dueAt = nextAttemptAt != null ? nextAttemptAt : windowStart.plus(window());
        if (now.isBefore(dueAt)) {
            return;
        }
        List<ConsumerRecord<String, String>> batch = List.copyOf(buffer);
        if (failedAttempts >= maxAttempts()) {
            sendToDeadLetter(batch, now);
        } else {
            save(batch, now);
        }
    }

    private void run(Consumer<String, String> kafkaConsumer) {
        try {
            subscribe(kafkaConsumer);
            while (running) {
                try {
                    pollOnce();
                } catch (Exception e) {
                    log.error("Config queue batch consumer failed to poll, next poll in {}", PAUSE_AFTER_POLL_ERROR, e);
                    Thread.sleep(PAUSE_AFTER_POLL_ERROR.toMillis());
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (running) {
                log.error("Config queue batch consumer stopped unexpectedly, config_queue is not read until restart");
            }
            kafkaConsumer.close();
            log.info("Config queue batch consumer stopped, unsaved records: {}", buffer.size());
        }
    }

    private void save(List<ConsumerRecord<String, String>> batch, Instant now) {
        try {
            processor.process(batch);
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable e) {
            failedAttempts++;
            lastFailure = e;
            log.error("Config queue batch of {} records failed, attempt {} of {}",
                batch.size(), failedAttempts, maxAttempts(), e);
            consumer.pause(consumer.assignment());
            if (failedAttempts >= maxAttempts()) {
                sendToDeadLetter(batch, now);
            } else {
                nextAttemptAt = now.plus(retryDelay(failedAttempts));
                log.warn("Config queue batch of {} records will be retried at {}", batch.size(), nextAttemptAt);
            }
            return;
        }
        complete(batch);
    }

    private void sendToDeadLetter(List<ConsumerRecord<String, String>> batch, Instant now) {
        try {
            deadLetterProducer.send(batch, lastFailure);
        } catch (Exception e) {
            consumer.pause(consumer.assignment());
            nextAttemptAt = now.plus(retryDelay(1));
            log.error("Config queue batch of {} records was not sent to the dead letter topic, next try at {}",
                batch.size(), nextAttemptAt, e);
            return;
        }
        complete(batch);
    }

    private void complete(List<ConsumerRecord<String, String>> batch) {
        Map<TopicPartition, OffsetAndMetadata> offsets = new HashMap<>();
        for (ConsumerRecord<String, String> record : batch) {
            offsets.merge(new TopicPartition(record.topic(), record.partition()),
                new OffsetAndMetadata(record.offset() + 1),
                (first, second) -> first.offset() >= second.offset() ? first : second);
        }
        try {
            consumer.commitSync(offsets);
            log.info("Config queue batch of {} records committed, offsets {}", batch.size(), offsets);
        } catch (Exception e) {
            log.warn("Offsets {} of the config queue batch were not committed, the records will be read again",
                offsets, e);
        }
        buffer.clear();
        resetBatchState();
    }

    private void resetBatchState() {
        windowStart = null;
        nextAttemptAt = null;
        failedAttempts = 0;
        lastFailure = null;
        consumer.resume(consumer.paused());
    }

    private Duration window() {
        return applicationProperties.getConfigQueueBatch().getWindow();
    }

    private int maxAttempts() {
        return Math.max(1, applicationProperties.getConfigQueueRetry().getMaxAttempts());
    }

    private Duration retryDelay(int failedAttempt) {
        ApplicationProperties.Retry retry = applicationProperties.getConfigQueueRetry();
        return Duration.ofMillis((long) (retry.getDelay() * Math.pow(retry.getMultiplier(), failedAttempt - 1)));
    }

    private class BatchRebalanceListener implements ConsumerRebalanceListener {

        @Override
        public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
            dropRecordsOf(partitions);
        }

        @Override
        public void onPartitionsLost(Collection<TopicPartition> partitions) {
            dropRecordsOf(partitions);
        }

        @Override
        public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
            if (nextAttemptAt != null) {
                consumer.pause(consumer.assignment());
            }
        }

        private void dropRecordsOf(Collection<TopicPartition> partitions) {
            int before = buffer.size();
            buffer.removeIf(record -> partitions.contains(new TopicPartition(record.topic(), record.partition())));
            if (before != buffer.size()) {
                log.info("Config queue batch: {} records of revoked partitions {} will be read by their new owner",
                    before - buffer.size(), partitions);
            }
            if (buffer.isEmpty()) {
                resetBatchState();
            }
        }
    }
}
