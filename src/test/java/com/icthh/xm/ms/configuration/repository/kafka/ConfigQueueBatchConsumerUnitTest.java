package com.icthh.xm.ms.configuration.repository.kafka;

import com.icthh.xm.commons.config.client.config.XmConfigProperties;
import com.icthh.xm.ms.configuration.config.ApplicationProperties;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class ConfigQueueBatchConsumerUnitTest {

    private static final String TOPIC = "config_queue";
    private static final TopicPartition P0 = new TopicPartition(TOPIC, 0);
    private static final TopicPartition P1 = new TopicPartition(TOPIC, 1);
    private static final Instant START = Instant.parse("2026-12-19T10:00:00Z");

    private final MockConsumer<String, String> kafka = new MockConsumer<>("earliest");
    private final ConfigQueueBatchProcessor processor = mock(ConfigQueueBatchProcessor.class);
    private final ConfigQueueDeadLetterProducer deadLetterProducer = mock(ConfigQueueDeadLetterProducer.class);
    private final ApplicationProperties applicationProperties = new ApplicationProperties();
    private final MutableClock clock = new MutableClock();

    private ConfigQueueBatchConsumer consumer;

    @BeforeEach
    void setUp() {
        applicationProperties.getConfigQueueRetry().setMaxAttempts(4);
        applicationProperties.getConfigQueueRetry().setDelay(10_000);
        applicationProperties.getConfigQueueRetry().setMultiplier(2);
        XmConfigProperties xmConfigProperties = new XmConfigProperties();
        xmConfigProperties.setKafkaConfigQueue(TOPIC);
        consumer = new ConfigQueueBatchConsumer(processor, deadLetterProducer, applicationProperties,
            xmConfigProperties, clock);
        consumer.subscribe(kafka);
        kafka.rebalance(List.of(P0, P1));
        kafka.updateBeginningOffsets(Map.of(P0, 0L, P1, 0L));
    }

    @Test
    void shouldCommitEverythingReadInWindowAsOneBatch() {
        add(P0, 0);
        pollAt(0);
        add(P1, 0);
        pollAt(4_000);
        pollAt(4_999);
        verify(processor, never()).process(anyList());

        pollAt(5_000);

        assertThat(processedBatches()).singleElement().satisfies(batch -> assertThat(batch)
            .extracting(ConsumerRecord::partition, ConsumerRecord::offset)
            .containsExactlyInAnyOrder(tuple(0, 0L), tuple(1, 0L)));
        assertThat(committed()).isEqualTo(Map.of(P0, 1L, P1, 1L));
    }

    @Test
    void shouldStartNewWindowAfterFlush() {
        add(P0, 0);
        pollAt(0);
        pollAt(5_000);
        add(P0, 1);
        pollAt(6_000);
        pollAt(10_999);
        verify(processor, times(1)).process(anyList());

        pollAt(11_000);

        assertThat(processedBatches()).hasSize(2).last().satisfies(batch -> assertThat(batch)
            .extracting(ConsumerRecord::offset).containsExactly(1L));
        assertThat(committed()).isEqualTo(Map.of(P0, 2L));
    }

    @Test
    void shouldRetrySameBatchAndKeepOffsetsOnFailure() {
        doThrow(new IllegalStateException("push rejected")).doNothing().when(processor).process(anyList());
        add(P0, 0);
        pollAt(0);

        pollAt(5_000);
        assertThat(committed()).isEmpty();
        assertThat(kafka.paused()).containsExactlyInAnyOrder(P0, P1);
        add(P0, 1);
        pollAt(14_999);
        verify(processor, times(1)).process(anyList());

        pollAt(15_000);

        assertThat(processedBatches()).hasSize(2).allSatisfy(batch -> assertThat(batch)
            .extracting(ConsumerRecord::offset).containsExactly(0L));
        assertThat(committed()).isEqualTo(Map.of(P0, 1L));
        assertThat(kafka.paused()).isEmpty();

        pollAt(16_000);
        pollAt(21_000);
        assertThat(processedBatches()).hasSize(3).last().satisfies(batch -> assertThat(batch)
            .extracting(ConsumerRecord::offset).containsExactly(1L));
    }

    @Test
    void shouldSendToDeadLetterAfterThreeRetries() {
        IllegalStateException failure = new IllegalStateException("push rejected");
        doThrow(failure).when(processor).process(anyList());
        add(P0, 0);
        pollAt(0);

        pollAt(5_000);
        pollAt(14_999);
        verify(processor, times(1)).process(anyList());
        pollAt(15_000);
        pollAt(34_999);
        verify(processor, times(2)).process(anyList());
        pollAt(35_000);
        pollAt(74_999);
        verify(processor, times(3)).process(anyList());
        assertThat(committed()).isEmpty();

        pollAt(75_000);

        verify(processor, times(4)).process(anyList());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ConsumerRecord<String, String>>> captor = ArgumentCaptor.forClass(List.class);
        verify(deadLetterProducer).send(captor.capture(), same(failure));
        assertThat(captor.getValue()).extracting(ConsumerRecord::offset).containsExactly(0L);
        assertThat(committed()).isEqualTo(Map.of(P0, 1L));
        assertThat(kafka.paused()).isEmpty();
    }

    @Test
    void shouldKeepOffsetsWhenDeadLetterFails() {
        applicationProperties.getConfigQueueRetry().setMaxAttempts(1);
        doThrow(new IllegalStateException("push rejected")).when(processor).process(anyList());
        doThrow(new IllegalStateException("kafka down")).doNothing()
            .when(deadLetterProducer).send(anyList(), any());
        add(P0, 0);
        pollAt(0);

        pollAt(5_000);
        assertThat(committed()).isEmpty();
        assertThat(kafka.paused()).containsExactlyInAnyOrder(P0, P1);
        pollAt(14_999);
        verify(deadLetterProducer, times(1)).send(anyList(), any());

        pollAt(15_000);

        verify(deadLetterProducer, times(2)).send(anyList(), any());
        verify(processor, times(1)).process(anyList());
        assertThat(committed()).isEqualTo(Map.of(P0, 1L));
        assertThat(kafka.paused()).isEmpty();
    }

    @Test
    void shouldDropRecordsOfRevokedPartitions() {
        add(P0, 0);
        add(P1, 0);
        pollAt(0);

        kafka.rebalance(List.of(P1));
        pollAt(5_000);

        assertThat(processedBatches()).singleElement().satisfies(batch -> assertThat(batch)
            .extracting(ConsumerRecord::partition).containsExactly(1));
    }

    @Test
    void shouldPauseAssignedPartitionsWhileWaitingForRetry() {
        doThrow(new IllegalStateException("push rejected")).when(processor).process(anyList());
        kafka.rebalance(List.of(P0));
        add(P0, 0);
        pollAt(0);
        pollAt(5_000);

        kafka.rebalance(List.of(P0, P1));

        assertThat(kafka.paused()).contains(P1);
    }

    @Test
    void shouldRetryBatchWhenProcessorThrowsError() {
        doThrow(new AssertionError("lep assert")).doNothing().when(processor).process(anyList());
        add(P0, 0);
        pollAt(0);

        pollAt(5_000);
        assertThat(committed()).isEmpty();
        assertThat(kafka.paused()).containsExactlyInAnyOrder(P0, P1);

        pollAt(15_000);

        verify(processor, times(2)).process(anyList());
        assertThat(committed()).isEqualTo(Map.of(P0, 1L));
    }

    @Test
    void shouldDisableAutoCommitAndAllowLongSave() {
        applicationProperties.getConfigQueueBatch().setMaxPollInterval(Duration.ofMinutes(30));

        Map<String, Object> properties = consumer.consumerProperties(
            Map.of("bootstrap.servers", "kafka:9092", "enable.auto.commit", true));

        assertThat(properties).containsEntry("bootstrap.servers", "kafka:9092")
            .containsEntry("enable.auto.commit", false)
            .containsEntry("max.poll.interval.ms", 1_800_000);
    }

    @Test
    void shouldCommitBatchSavedWhileStopping() throws InterruptedException {
        applicationProperties.getConfigQueueBatch().setWindow(Duration.ZERO);
        WakeupAwareConsumer threadKafka = new WakeupAwareConsumer();
        CountDownLatch saving = new CountDownLatch(1);
        doAnswer(invocation -> {
            saving.countDown();
            threadKafka.awaitWakeup();
            return null;
        }).when(processor).process(anyList());
        ConfigQueueBatchConsumer threadConsumer = new ConfigQueueBatchConsumer(processor, deadLetterProducer,
            applicationProperties, new XmConfigProperties(), clock);

        threadConsumer.start(threadKafka);
        waitUntilSubscribed(threadKafka);
        threadKafka.rebalance(List.of(P0));
        threadKafka.updateBeginningOffsets(Map.of(P0, 0L));
        threadKafka.addRecord(new ConsumerRecord<>(TOPIC, 0, 0L, "key", "value"));
        assertThat(saving.await(5, TimeUnit.SECONDS)).isTrue();
        threadConsumer.stop();

        assertThat(threadKafka.closed()).isTrue();
        assertThat(threadKafka.lastCommit).isEqualTo(Map.of(P0, new OffsetAndMetadata(1L)));
    }

    @Test
    void shouldCloseConsumerOnStop() throws InterruptedException {
        MockConsumer<String, String> threadKafka = new MockConsumer<>("earliest");
        XmConfigProperties xmConfigProperties = new XmConfigProperties();
        ConfigQueueBatchConsumer threadConsumer = new ConfigQueueBatchConsumer(processor, deadLetterProducer,
            applicationProperties, xmConfigProperties, clock);

        threadConsumer.start(threadKafka);
        waitUntilSubscribed(threadKafka);
        threadConsumer.stop();

        assertThat(threadKafka.closed()).isTrue();
    }

    private static void waitUntilSubscribed(MockConsumer<String, String> kafka) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (kafka.subscription().isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(kafka.subscription()).containsExactly(TOPIC);
    }

    private void add(TopicPartition partition, long offset) {
        kafka.addRecord(new ConsumerRecord<>(TOPIC, partition.partition(), offset, "key", "value-" + offset));
    }

    private void pollAt(long millis) {
        clock.instant = START.plusMillis(millis);
        consumer.pollOnce();
    }

    @SuppressWarnings("unchecked")
    private List<List<ConsumerRecord<String, String>>> processedBatches() {
        ArgumentCaptor<List<ConsumerRecord<String, String>>> captor = ArgumentCaptor.forClass(List.class);
        verify(processor, atLeastOnce()).process(captor.capture());
        return captor.getAllValues();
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

    /**
     * Like the real KafkaConsumer, the commit after wakeup() throws WakeupException.
     */
    private static class WakeupAwareConsumer extends MockConsumer<String, String> {

        private final CountDownLatch wakeup = new CountDownLatch(1);
        private volatile Map<TopicPartition, OffsetAndMetadata> lastCommit;

        WakeupAwareConsumer() {
            super("earliest");
        }

        @Override
        public synchronized void wakeup() {
            wakeup.countDown();
            super.wakeup();
        }

        @Override
        public synchronized void commitSync(Map<TopicPartition, OffsetAndMetadata> offsets) {
            if (wakeup.getCount() == 0) {
                throw new WakeupException();
            }
            super.commitSync(offsets);
            lastCommit = Map.copyOf(offsets);
        }

        void awaitWakeup() throws InterruptedException {
            wakeup.await(1, TimeUnit.SECONDS);
        }
    }

    private static class MutableClock extends Clock {

        private Instant instant = START;

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
