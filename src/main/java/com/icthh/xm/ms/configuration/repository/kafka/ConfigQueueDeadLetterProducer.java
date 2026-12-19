package com.icthh.xm.ms.configuration.repository.kafka;

import com.icthh.xm.commons.config.client.config.XmConfigProperties;
import com.icthh.xm.ms.configuration.config.ApplicationProperties;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

import static java.util.stream.Collectors.joining;
import static org.apache.commons.lang3.StringUtils.isNotBlank;

/**
 * Sends the records of a config_queue batch that could not be saved to the dead letter topic,
 * with the headers of the Spring Kafka dead letter publishing.
 */
@Slf4j
@Component
public class ConfigQueueDeadLetterProducer {

    private static final String DEAD_LETTER_SUFFIX = "_dead_queue";

    private final KafkaTemplate<String, String> template;
    private final ApplicationProperties applicationProperties;
    private final XmConfigProperties xmConfigProperties;
    private final ObjectMapper objectMapper = JsonMapper.builder().build();

    public ConfigQueueDeadLetterProducer(KafkaTemplate<String, String> template,
                                         ApplicationProperties applicationProperties,
                                         XmConfigProperties xmConfigProperties) {
        this.template = template;
        this.applicationProperties = applicationProperties;
        this.xmConfigProperties = xmConfigProperties;
    }

    /**
     * Sends the records and waits until the broker confirms all of them; throws when one was not confirmed.
     * @param records the records of the batch
     * @param cause the error of the last attempt to save the batch
     */
    public void send(List<ConsumerRecord<String, String>> records, Throwable cause) {
        String topic = deadLetterTopic();
        List<CompletableFuture<SendResult<String, String>>> results = records.stream()
            .map(record -> template.send(toDeadLetter(topic, record, cause)))
            .toList();
        try {
            CompletableFuture.allOf(results.toArray(CompletableFuture[]::new)).join();
        } catch (RuntimeException e) {
            throw new IllegalStateException("Config queue batch was not sent to the dead letter topic " + topic, e);
        }
        log.error("Config queue batch of {} records sent to the dead letter topic {}: {}", records.size(), topic,
            records.stream().map(this::describe).collect(joining(", ")));
    }

    private String deadLetterTopic() {
        String topic = applicationProperties.getConfigQueueBatch().getDeadLetterTopic();
        return isNotBlank(topic) ? topic : xmConfigProperties.getKafkaConfigQueue() + DEAD_LETTER_SUFFIX;
    }

    private String describe(ConsumerRecord<String, String> record) {
        return record.topic() + "-" + record.partition() + "@" + record.offset() + " event_id=" + eventIdOf(record);
    }

    private String eventIdOf(ConsumerRecord<String, String> record) {
        try {
            JsonNode eventId = objectMapper.readTree(record.value()).get("eventId");
            return eventId == null || eventId.isNull() ? null : eventId.asString();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static ProducerRecord<String, String> toDeadLetter(String topic, ConsumerRecord<String, String> record,
                                                               Throwable cause) {
        RecordHeaders headers = new RecordHeaders();
        for (Header header : record.headers()) {
            headers.add(header);
        }
        headers.add(KafkaHeaders.DLT_ORIGINAL_TOPIC, record.topic().getBytes(StandardCharsets.UTF_8));
        headers.add(KafkaHeaders.DLT_ORIGINAL_PARTITION,
            ByteBuffer.allocate(Integer.BYTES).putInt(record.partition()).array());
        headers.add(KafkaHeaders.DLT_ORIGINAL_OFFSET, ByteBuffer.allocate(Long.BYTES).putLong(record.offset()).array());
        headers.add(KafkaHeaders.DLT_EXCEPTION_FQCN, cause.getClass().getName().getBytes(StandardCharsets.UTF_8));
        headers.add(KafkaHeaders.DLT_EXCEPTION_MESSAGE,
            Objects.toString(cause.getMessage(), "").getBytes(StandardCharsets.UTF_8));
        return new ProducerRecord<>(topic, null, record.key(), record.value(), headers);
    }
}
