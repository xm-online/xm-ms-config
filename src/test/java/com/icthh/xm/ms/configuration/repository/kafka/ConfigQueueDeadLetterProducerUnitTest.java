package com.icthh.xm.ms.configuration.repository.kafka;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.icthh.xm.commons.config.client.config.XmConfigProperties;
import com.icthh.xm.ms.configuration.config.ApplicationProperties;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.KafkaHeaders;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConfigQueueDeadLetterProducerUnitTest {

    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, String> template = mock(KafkaTemplate.class);
    private final ApplicationProperties applicationProperties = new ApplicationProperties();
    private final XmConfigProperties xmConfigProperties = new XmConfigProperties();
    private final ConfigQueueDeadLetterProducer producer =
        new ConfigQueueDeadLetterProducer(template, applicationProperties, xmConfigProperties);

    @Test
    @SuppressWarnings("unchecked")
    void shouldSendEveryRecordWithOriginalCoordinates() {
        when(template.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.completedFuture(null));
        RecordHeaders headers = new RecordHeaders();
        headers.add("trace", "t1".getBytes(StandardCharsets.UTF_8));

        producer.send(List.of(record(2, 17L, "k", "v1", headers), record(0, 3L, null, "v2", new RecordHeaders())),
            new IllegalStateException("push rejected"));

        ArgumentCaptor<ProducerRecord<String, String>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(template, times(2)).send(captor.capture());
        ProducerRecord<String, String> first = captor.getAllValues().get(0);
        assertEquals("config_queue_dead_queue", first.topic());
        assertEquals("k", first.key());
        assertEquals("v1", first.value());
        assertEquals("t1", text(first.headers(), "trace"));
        assertEquals("config_queue", text(first.headers(), KafkaHeaders.DLT_ORIGINAL_TOPIC));
        assertEquals(2, ByteBuffer.wrap(first.headers().lastHeader(KafkaHeaders.DLT_ORIGINAL_PARTITION).value()).getInt());
        assertEquals(17L, ByteBuffer.wrap(first.headers().lastHeader(KafkaHeaders.DLT_ORIGINAL_OFFSET).value()).getLong());
        assertEquals("java.lang.IllegalStateException", text(first.headers(), KafkaHeaders.DLT_EXCEPTION_FQCN));
        assertEquals("push rejected", text(first.headers(), KafkaHeaders.DLT_EXCEPTION_MESSAGE));
        assertEquals("v2", captor.getAllValues().get(1).value());
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldFailWhenSendFails() {
        when(template.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.failedFuture(new KafkaException("down")));
        List<ConsumerRecord<String, String>> records = List.of(record(0, 1L, null, "v", new RecordHeaders()));
        IllegalStateException cause = new IllegalStateException("push rejected");

        assertThrows(IllegalStateException.class, () -> producer.send(records, cause));
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldNameDeadLetterTopicAfterConfigQueue() {
        when(template.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.completedFuture(null));
        xmConfigProperties.setKafkaConfigQueue("env1_config_queue");

        producer.send(List.of(record(0, 1L, null, "v", new RecordHeaders())), new IllegalStateException("x"));

        ArgumentCaptor<ProducerRecord<String, String>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(template).send(captor.capture());
        assertEquals("env1_config_queue_dead_queue", captor.getValue().topic());
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldUseConfiguredDeadLetterTopic() {
        when(template.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.completedFuture(null));
        applicationProperties.getConfigQueueBatch().setDeadLetterTopic("custom_dead_letter");

        producer.send(List.of(record(0, 1L, null, "v", new RecordHeaders())), new IllegalStateException("x"));

        ArgumentCaptor<ProducerRecord<String, String>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(template).send(captor.capture());
        assertEquals("custom_dead_letter", captor.getValue().topic());
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldSendErrorThatIsNotException() {
        when(template.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.completedFuture(null));

        producer.send(List.of(record(0, 1L, null, "v", new RecordHeaders())), new AssertionError("lep assert"));

        ArgumentCaptor<ProducerRecord<String, String>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(template).send(captor.capture());
        assertEquals("java.lang.AssertionError", text(captor.getValue().headers(), KafkaHeaders.DLT_EXCEPTION_FQCN));
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldLogEventIdsAndCoordinatesOfDeadLetteredRecords() {
        when(template.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.completedFuture(null));
        Logger logger = (Logger) LoggerFactory.getLogger(ConfigQueueDeadLetterProducer.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            producer.send(List.of(
                record(2, 17L, null, "{\"eventId\":\"e-17\",\"eventType\":\"UPDATE_CONFIG\"}", new RecordHeaders()),
                record(0, 3L, null, "not a json", new RecordHeaders())), new IllegalStateException("x"));
        } finally {
            logger.detachAppender(appender);
        }

        assertThat(appender.list).singleElement().satisfies(event -> assertThat(event.getFormattedMessage())
            .contains("config_queue-2@17 event_id=e-17").contains("config_queue-0@3 event_id=null"));
    }

    private static ConsumerRecord<String, String> record(int partition, long offset, String key, String value,
                                                         Headers headers) {
        return new ConsumerRecord<>("config_queue", partition, offset, 1L, TimestampType.CREATE_TIME, 0, 0,
            key, value, headers, Optional.empty());
    }

    private static String text(Headers headers, String key) {
        return new String(headers.lastHeader(key).value(), StandardCharsets.UTF_8);
    }
}
