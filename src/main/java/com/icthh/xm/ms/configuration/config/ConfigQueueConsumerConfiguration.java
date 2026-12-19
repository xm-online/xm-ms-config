package com.icthh.xm.ms.configuration.config;

import com.icthh.xm.commons.config.client.config.XmConfigProperties;
import com.icthh.xm.ms.configuration.repository.kafka.ConfigQueueBatchProcessor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.common.TopicPartition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.BatchAcknowledgingMessageListener;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.KafkaMessageListenerContainer;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.listener.RetryListener;
import org.springframework.util.backoff.ExponentialBackOff;

import java.time.Duration;
import java.util.Properties;

/**
 * The consumer of config_queue. A batch is saved when the batch window has passed since its first update was sent:
 * until then the batch is read again, so {@link ConfigQueueBatchProcessor} saves all the updates sent in the window
 * with one commit. A failed batch is retried with the config queue back off and then sent to
 * {@code <config queue>_dead_queue}. The offsets are committed after the batch is saved or sent there.
 */
@Slf4j
@Configuration
public class ConfigQueueConsumerConfiguration {

    private static final String DEAD_LETTER_SUFFIX = "_dead_queue";

    /**
     * Started by {@link com.icthh.xm.ms.configuration.listener.ApplicationStartup} when kafka is enabled.
     */
    @Bean
    public MessageListenerContainer configQueueListenerContainer(ConsumerFactory<String, String> consumerFactory,
                                                                 KafkaTemplate<String, String> kafkaTemplate,
                                                                 ConfigQueueBatchProcessor processor,
                                                                 ApplicationProperties applicationProperties,
                                                                 XmConfigProperties xmConfigProperties) {
        ApplicationProperties.ConfigQueue configQueue = applicationProperties.getConfigQueue();
        String topic = xmConfigProperties.getKafkaConfigQueue();

        ContainerProperties containerProperties = new ContainerProperties(topic);
        containerProperties.setAckMode(ContainerProperties.AckMode.MANUAL);
        containerProperties.setMessageListener(batchListener(processor, configQueue.getBatchWindow()));
        containerProperties.setPollTimeout(configQueue.getPollTimeout().toMillis());
        containerProperties.setShutdownTimeout(configQueue.getShutdownTimeout().toMillis());
        containerProperties.setKafkaConsumerProperties(consumerProperties(applicationProperties));

        var container = new KafkaMessageListenerContainer<>(consumerFactory, containerProperties);
        container.setCommonErrorHandler(errorHandler(kafkaTemplate, configQueue.getRetry(), topic + DEAD_LETTER_SUFFIX));
        container.setAutoStartup(false);
        return container;
    }

    /**
     * Until the batch window of the first update has passed, nack puts the consumer back to the first update and
     * pauses it for the rest of the window; then the batch is read again with the updates sent after it.
     */
    private static BatchAcknowledgingMessageListener<String, String> batchListener(ConfigQueueBatchProcessor processor,
                                                                                Duration batchWindow) {
        return (records, acknowledgment) -> {
            long firstSent = records.stream().mapToLong(ConsumerRecord::timestamp).min().orElseThrow();
            Duration wait = batchWindow.minusMillis(System.currentTimeMillis() - firstSent);
            if (wait.isPositive()) {
                acknowledgment.nack(0, wait);
                return;
            }
            processor.process(records);
            acknowledgment.acknowledge();
        };
    }

    private static Properties consumerProperties(ApplicationProperties applicationProperties) {
        Properties properties = new Properties();
        properties.setProperty(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        properties.setProperty(ConsumerConfig.METADATA_MAX_AGE_CONFIG,
            String.valueOf(applicationProperties.getKafkaMetadataMaxAge()));
        properties.setProperty(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG,
            String.valueOf(applicationProperties.getConfigQueue().getMaxPollInterval().toMillis()));
        return properties;
    }

    private static DefaultErrorHandler errorHandler(KafkaTemplate<String, String> kafkaTemplate,
                                                    ApplicationProperties.Retry retry, String deadLetterTopic) {
        var recoverer = new DeadLetterPublishingRecoverer(kafkaTemplate,
            (record, e) -> new TopicPartition(deadLetterTopic, -1));
        ExponentialBackOff backOff = new ExponentialBackOff(retry.getDelay(), retry.getMultiplier());
        backOff.setMaxInterval(Long.MAX_VALUE);
        // max-attempts counts the first attempt, the back off counts only the retries
        backOff.setMaxAttempts(retry.getMaxAttempts() - 1L);
        var errorHandler = new DefaultErrorHandler(recoverer, backOff);
        errorHandler.setRetryListeners(new BatchRetryLog(retry.getMaxAttempts(), deadLetterTopic));
        return errorHandler;
    }

    private record BatchRetryLog(int maxAttempts, String deadLetterTopic) implements RetryListener {

        @Override
        public void failedDelivery(ConsumerRecord<?, ?> record, Exception ex, int deliveryAttempt) {
            // not called for a batch listener
        }

        @Override
        public void failedDelivery(ConsumerRecords<?, ?> records, Exception ex, int deliveryAttempt) {
            log.error("Config queue batch of {} records failed, attempt {} of {}",
                records.count(), deliveryAttempt, maxAttempts, ex);
        }

        @Override
        public void recovered(ConsumerRecords<?, ?> records, Exception ex) {
            log.error("Config queue batch of {} records is sent to the dead letter topic {}",
                records.count(), deadLetterTopic);
        }
    }
}
