package com.icthh.xm.ms.configuration.repository.kafka;

import com.icthh.xm.commons.config.client.config.XmConfigProperties;
import com.icthh.xm.ms.configuration.config.ApplicationProperties;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class ConfigQueueBatchConsumerUnitTest {

    private static final String TOPIC = "config_queue";
    private static final TopicPartition P0 = new TopicPartition(TOPIC, 0);
    private static final TopicPartition P1 = new TopicPartition(TOPIC, 1);

    private final MockConsumer<String, String> kafka = new MockConsumer<>("earliest");
    private final ConfigQueueBatchProcessor processor = mock(ConfigQueueBatchProcessor.class);
    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
    private final ApplicationProperties applicationProperties = new ApplicationProperties();

    private ConfigQueueBatchConsumer consumer;

    @BeforeEach
    void setUp() {
        applicationProperties.setConfigQueueBatchWindow(Duration.ZERO);
        applicationProperties.getConfigQueueRetry().setMaxAttempts(4);
        applicationProperties.getConfigQueueRetry().setDelay(0);
        applicationProperties.getConfigQueueRetry().setMultiplier(2);
        XmConfigProperties xmConfigProperties = new XmConfigProperties();
        xmConfigProperties.setKafkaConfigQueue(TOPIC);
        consumer = new ConfigQueueBatchConsumer(processor, kafkaTemplate, applicationProperties, xmConfigProperties);
        consumer.subscribe(kafka);
        kafka.rebalance(List.of(P0, P1));
        kafka.updateBeginningOffsets(Map.of(P0, 0L, P1, 0L));
    }

    @Test
    void shouldSaveEverythingReadWithinWindowWithOneCall() {
        applicationProperties.setConfigQueueBatchWindow(Duration.ofHours(1));
        add(P0, 0);
        consumer.pollOnce();
        add(P1, 0);
        consumer.pollOnce();
        verify(processor, never()).process(anyList());

        applicationProperties.setConfigQueueBatchWindow(Duration.ZERO);
        consumer.pollOnce();

        assertThat(processedBatch()).extracting(ConsumerRecord::partition, ConsumerRecord::offset)
            .containsExactlyInAnyOrder(tuple(0, 0L), tuple(1, 0L));
        assertThat(committed()).isEqualTo(Map.of(P0, 1L, P1, 1L));
    }

    @Test
    void shouldRetryBatchUntilItIsSaved() {
        doThrow(new IllegalStateException("push rejected")).doNothing().when(processor).process(anyList());
        add(P0, 0);

        consumer.pollOnce();

        verify(processor, times(2)).process(anyList());
        assertThat(committed()).containsEntry(P0, 1L);
        verifyNoInteractions(kafkaTemplate);
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldSendBatchToDeadLetterTopicAfterThreeRetries() {
        doThrow(new IllegalStateException("push rejected")).when(processor).process(anyList());
        doReturn(CompletableFuture.completedFuture(null)).when(kafkaTemplate).send(any(ProducerRecord.class));
        add(P0, 0);
        add(P1, 0);

        consumer.pollOnce();

        verify(processor, times(4)).process(anyList());
        ArgumentCaptor<ProducerRecord<String, String>> sent = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate, times(2)).send(sent.capture());
        assertThat(sent.getAllValues()).extracting(ProducerRecord::topic, ProducerRecord::value)
            .containsExactlyInAnyOrder(tuple("config_queue_dead_queue", "value-0-0"),
                tuple("config_queue_dead_queue", "value-1-0"));
        assertThat(committed()).isEqualTo(Map.of(P0, 1L, P1, 1L));
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldKeepBatchWhenDeadLetterTopicIsNotAvailable() {
        doThrow(new IllegalStateException("push rejected")).when(processor).process(anyList());
        doReturn(CompletableFuture.failedFuture(new IllegalStateException("broker is down")))
            .when(kafkaTemplate).send(any(ProducerRecord.class));
        add(P0, 0);

        assertThatThrownBy(consumer::pollOnce).isInstanceOf(RuntimeException.class);
        assertThat(committed()).isEmpty();

        doNothing().when(processor).process(anyList());
        consumer.pollOnce();

        assertThat(committed()).containsEntry(P0, 1L);
    }

    @Test
    void shouldSaveBatchWhenPartitionsAreRevoked() {
        applicationProperties.setConfigQueueBatchWindow(Duration.ofHours(1));
        add(P0, 0);
        consumer.pollOnce();

        consumer.onPartitionsRevoked(List.of(P0));

        verify(processor).process(anyList());
        assertThat(committed()).containsEntry(P0, 1L);
    }

    @Test
    void shouldNotSaveBatchWhenPartitionsAreLost() {
        applicationProperties.setConfigQueueBatchWindow(Duration.ofHours(1));
        add(P0, 0);
        consumer.pollOnce();

        consumer.onPartitionsLost(List.of(P0, P1));
        applicationProperties.setConfigQueueBatchWindow(Duration.ZERO);
        consumer.pollOnce();

        verify(processor, never()).process(anyList());
        assertThat(committed()).isEmpty();
    }

    private void add(TopicPartition partition, long offset) {
        kafka.addRecord(new ConsumerRecord<>(TOPIC, partition.partition(), offset, "key",
            "value-" + partition.partition() + "-" + offset));
    }

    @SuppressWarnings("unchecked")
    private List<ConsumerRecord<String, String>> processedBatch() {
        ArgumentCaptor<List<ConsumerRecord<String, String>>> captor = ArgumentCaptor.forClass(List.class);
        verify(processor).process(captor.capture());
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
}
