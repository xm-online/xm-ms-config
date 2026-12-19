package com.icthh.xm.ms.configuration.config;

import com.icthh.xm.commons.config.client.config.XmConfigProperties;
import com.icthh.xm.ms.configuration.repository.kafka.ConfigQueueBatchProcessor;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.BatchAcknowledgingMessageListener;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.support.Acknowledgment;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import static org.apache.kafka.clients.consumer.ConsumerConfig.GROUP_ID_CONFIG;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ConfigQueueConsumerConfigurationUnitTest {

    private static final String TOPIC = "config_queue";
    private static final TopicPartition P0 = new TopicPartition(TOPIC, 0);
    private static final TopicPartition P1 = new TopicPartition(TOPIC, 1);
    private static final long WAIT_MS = 10_000;

    private final MockConsumer<String, String> kafka = new MockConsumer<>("earliest");
    private final ConfigQueueBatchProcessor processor = mock(ConfigQueueBatchProcessor.class);
    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
    private final ApplicationProperties applicationProperties = new ApplicationProperties();

    private MessageListenerContainer container;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ApplicationProperties.ConfigQueue configQueue = applicationProperties.getConfigQueue();
        configQueue.setBatchWindow(Duration.ofMillis(50));
        configQueue.setPollTimeout(Duration.ofMillis(10));
        configQueue.setMaxPollInterval(Duration.ofMinutes(5));
        configQueue.setShutdownTimeout(Duration.ofSeconds(5));
        configQueue.getRetry().setMaxAttempts(4);
        configQueue.getRetry().setDelay(0);
        configQueue.getRetry().setMultiplier(2);
        applicationProperties.setKafkaMetadataMaxAge(60000);
        XmConfigProperties xmConfigProperties = new XmConfigProperties();
        xmConfigProperties.setKafkaConfigQueue(TOPIC);

        ConsumerFactory<String, String> consumerFactory = mock(ConsumerFactory.class);
        when(consumerFactory.createConsumer(any(), any(), any(), any())).thenReturn(kafka);
        when(consumerFactory.getConfigurationProperties()).thenReturn(Map.of(GROUP_ID_CONFIG, "config"));

        container = new ConfigQueueConsumerConfiguration().configQueueListenerContainer(consumerFactory,
            kafkaTemplate, processor, applicationProperties, xmConfigProperties);
    }

    @AfterEach
    void tearDown() {
        container.stop();
    }

    @Test
    void shouldNotStartWithContext() {
        assertThat(container.isAutoStartup()).isFalse();
    }

    @Test
    void shouldReadBatchAgainWhenBatchWindowOfItsFirstUpdateIsNotOver() {
        Acknowledgment acknowledgment = mock(Acknowledgment.class);
        long now = System.currentTimeMillis();

        listener().onMessage(List.of(sentAt(now), sentAt(now - 20)), acknowledgment);

        ArgumentCaptor<Duration> wait = ArgumentCaptor.forClass(Duration.class);
        verify(acknowledgment).nack(eq(0), wait.capture());
        assertThat(wait.getValue()).isPositive().isLessThanOrEqualTo(Duration.ofMillis(30));
        verify(acknowledgment, never()).acknowledge();
        verifyNoInteractions(processor);
    }

    @Test
    void shouldSaveBatchWhenBatchWindowOfItsFirstUpdateIsOver() {
        Acknowledgment acknowledgment = mock(Acknowledgment.class);
        long now = System.currentTimeMillis();
        List<ConsumerRecord<String, String>> records = List.of(sentAt(now), sentAt(now - 50));

        listener().onMessage(records, acknowledgment);

        verify(processor).process(records);
        verify(acknowledgment).acknowledge();
        verify(acknowledgment, never()).nack(anyInt(), any(Duration.class));
    }

    @Test
    void shouldSaveRecordsReadAtOnceWithOneCallAndCommitThem() {
        startWithRecords(P0, P1);

        assertThat(processedBatch()).extracting(ConsumerRecord::partition, ConsumerRecord::offset)
            .containsExactlyInAnyOrder(tuple(0, 0L), tuple(1, 0L));
        await(() -> committed().equals(Map.of(P0, 1L, P1, 1L)));
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldRetryBatchUntilItIsSaved() {
        doThrow(new IllegalStateException("push rejected")).doNothing().when(processor).process(anyList());

        startWithRecords(P0);

        verify(processor, timeout(WAIT_MS).times(2)).process(anyList());
        await(() -> committed().get(P0) == 1L);
        verify(kafkaTemplate, never()).send(any(ProducerRecord.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldSendBatchToDeadLetterTopicAfterThreeRetries() {
        doThrow(new IllegalStateException("push rejected")).when(processor).process(anyList());
        doReturn(CompletableFuture.completedFuture(null)).when(kafkaTemplate).send(any(ProducerRecord.class));

        startWithRecords(P0, P1);

        verify(processor, timeout(WAIT_MS).times(4)).process(anyList());
        ArgumentCaptor<ProducerRecord<String, String>> sent = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate, timeout(WAIT_MS).times(2)).send(sent.capture());
        assertThat(sent.getAllValues()).extracting(ProducerRecord::topic, ProducerRecord::value)
            .containsExactlyInAnyOrder(tuple("config_queue_dead_queue", "value-0"),
                tuple("config_queue_dead_queue", "value-1"));
        await(() -> committed().equals(Map.of(P0, 1L, P1, 1L)));
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldReadBatchAgainWhenDeadLetterTopicIsNotAvailable() {
        doThrow(new IllegalStateException("push rejected")).when(processor).process(anyList());
        doReturn(CompletableFuture.failedFuture(new IllegalStateException("broker is down")))
            .when(kafkaTemplate).send(any(ProducerRecord.class));

        startWithRecords(P0);

        verify(kafkaTemplate, timeout(WAIT_MS)).send(any(ProducerRecord.class));
        await(() -> kafka.position(P0) == 0L);
        assertThat(committed()).containsEntry(P0, 0L);
    }

    private void startWithRecords(TopicPartition... partitions) {
        kafka.schedulePollTask(() -> {
            kafka.updateBeginningOffsets(Map.of(P0, 0L, P1, 0L));
            kafka.rebalance(List.of(P0, P1));
            for (TopicPartition partition : partitions) {
                kafka.addRecord(new ConsumerRecord<>(TOPIC, partition.partition(), 0L, "key",
                    "value-" + partition.partition()));
            }
        });
        container.start();
    }

    @SuppressWarnings("unchecked")
    private BatchAcknowledgingMessageListener<String, String> listener() {
        return (BatchAcknowledgingMessageListener<String, String>) container.getContainerProperties()
            .getMessageListener();
    }

    private static ConsumerRecord<String, String> sentAt(long timestamp) {
        return new ConsumerRecord<>(TOPIC, 0, 0L, timestamp, TimestampType.CREATE_TIME, 0, 0, "key", "value",
            new RecordHeaders(), Optional.empty());
    }

    @SuppressWarnings("unchecked")
    private List<ConsumerRecord<String, String>> processedBatch() {
        ArgumentCaptor<List<ConsumerRecord<String, String>>> captor = ArgumentCaptor.forClass(List.class);
        verify(processor, timeout(WAIT_MS)).process(captor.capture());
        return captor.getValue();
    }

    private Map<TopicPartition, Long> committed() {
        Map<TopicPartition, Long> offsets = new HashMap<>();
        kafka.committed(Set.of(P0, P1)).forEach((partition, offset) -> {
            if (offset != null) {
                offsets.put(partition, offset.offset());
            }
        });
        return offsets;
    }

    private static void await(BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + WAIT_MS;
        while (!condition.getAsBoolean()) {
            assertThat(System.currentTimeMillis()).as("the condition is not met in %d ms", WAIT_MS)
                .isLessThan(deadline);
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }
}
