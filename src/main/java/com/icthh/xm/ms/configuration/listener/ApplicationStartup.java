package com.icthh.xm.ms.configuration.listener;

import com.icthh.xm.commons.config.client.config.XmConfigProperties;
import com.icthh.xm.commons.logging.util.MdcUtils;
import com.icthh.xm.commons.permission.inspector.PrivilegeInspector;
import com.icthh.xm.ms.configuration.config.ApplicationProperties;
import com.icthh.xm.ms.configuration.repository.kafka.ConfigQueueBatchConsumer;
import com.icthh.xm.ms.configuration.repository.kafka.InMemoryConfigQueueConsumer;
import com.icthh.xm.ms.configuration.repository.kafka.SystemQueueConsumer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.MessageListener;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

@Component
@RequiredArgsConstructor
@Slf4j
@SuppressWarnings("unused")
public class ApplicationStartup implements ApplicationListener<ApplicationReadyEvent> {

    private final ApplicationProperties applicationProperties;
    private final ConsumerFactory<String, String> consumerFactory;
    private final SystemQueueConsumer systemQueueConsumer;
    private final ConfigQueueBatchConsumer configQueueBatchConsumer;
    private final InMemoryConfigQueueConsumer inMemoryconfigQueueConsumer;
    private final XmConfigProperties xmConfigProperties;
    private final PrivilegeInspector privilegeInspector;

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        if (applicationProperties.isKafkaEnabled()) {
            createKafkaConsumers();
            privilegeInspector.readPrivileges(MdcUtils.getRid());
        } else {
            log.warn("WARNING! Privileges inspection is disabled by "
                + "configuration parameter 'application.kafka-enabled'");
        }
    }

    private void createKafkaConsumers() {
        createKafkaConsumer(applicationProperties.getKafkaSystemQueue(), systemQueueConsumer::consumeEvent);
        configQueueBatchConsumer.start(createConfigQueueConsumer());
        createKafkaConsumerWithUuidGroup(applicationProperties.getKafkaInMemoryConfigTopic(), inMemoryconfigQueueConsumer::consumeEvent);
    }

    private void createKafkaConsumer(String name, MessageListener<String, String> consumeEvent) {
        createKafkaConsumer(name, consumeEvent, null);
    }

    private void createKafkaConsumerWithUuidGroup(String name, MessageListener<String, String> consumeEvent) {
        createKafkaConsumer(name, consumeEvent, UUID.randomUUID().toString());
    }

    private void createKafkaConsumer(String name, MessageListener<String, String> consumeEvent, String groupId) {
        log.info("Creating kafka consumer for topic {}", name);
        ContainerProperties containerProps = new ContainerProperties(name);

        Map<String, Object> props = new HashMap<>(consumerFactory.getConfigurationProperties());
        if (groupId != null) {
            props.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        }
        props.put(ConsumerConfig.METADATA_MAX_AGE_CONFIG, applicationProperties.getKafkaMetadataMaxAge());
        ConsumerFactory<String, String> factory = new DefaultKafkaConsumerFactory<>(props,
            new StringDeserializer(), new StringDeserializer());

        ConcurrentMessageListenerContainer<String, String> container =
            new ConcurrentMessageListenerContainer<>(factory, containerProps);
        container.setupMessageListener(consumeEvent);
        container.start();
        log.info("Successfully created kafka consumer for topic {}", name);
    }

    private Consumer<String, String> createConfigQueueConsumer() {
        log.info("Creating kafka consumer for topic {}", xmConfigProperties.getKafkaConfigQueue());
        Map<String, Object> props = new HashMap<>(consumerFactory.getConfigurationProperties());
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        props.put(ConsumerConfig.METADATA_MAX_AGE_CONFIG, applicationProperties.getKafkaMetadataMaxAge());
        return new DefaultKafkaConsumerFactory<>(props, new StringDeserializer(), new StringDeserializer())
            .createConsumer();
    }
}
