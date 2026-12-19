package com.icthh.xm.ms.configuration.repository.kafka;

import com.icthh.xm.commons.config.client.repository.message.ConfigurationUpdateMessage;
import com.icthh.xm.commons.config.domain.ConfigQueueEvent;
import com.icthh.xm.commons.config.domain.Configuration;
import com.icthh.xm.commons.lep.api.LepManagementService;
import com.icthh.xm.commons.tenant.TenantContextHolder;
import com.icthh.xm.commons.tenant.TenantContextUtils;
import com.icthh.xm.commons.tenant.TenantKey;
import com.icthh.xm.commons.tenant.internal.DefaultTenantContextHolder;
import com.icthh.xm.ms.configuration.service.ConfigurationService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.apache.commons.codec.digest.DigestUtils.sha1Hex;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class ConfigQueueBatchProcessorUnitTest {

    private static final String TOPIC = "config_queue";

    private final ObjectMapper objectMapper = JsonMapper.builder().build();
    private final ConfigurationService configurationService = mock(ConfigurationService.class);
    private final TenantContextHolder tenantContextHolder = new DefaultTenantContextHolder();
    private final LepManagementService lepManagementService = mock(LepManagementService.class);
    private final ConfigQueueBatchProcessor processor = new ConfigQueueBatchProcessor(configurationService,
        tenantContextHolder, lepManagementService);

    private long offset;

    @Test
    void shouldSaveAllUpdatesOfBatchInOneCallUnderSuperTenant() {
        List<String> savedUnder = new ArrayList<>();
        doAnswer(invocation -> {
            savedUnder.add(TenantContextUtils.getRequiredTenantKeyValue(tenantContextHolder));
            return null;
        }).when(configurationService).saveConfigurations(anyList(), anyMap());

        processor.process(List.of(
            update("A", 1, "/config/tenants/A/a.yml", "a", null),
            update("B", 2, "/config/tenants/B/b.yml", "b", null),
            update("A", 3, "/config/tenants/A/c.yml", "c", null)));

        assertThat(savedConfigs()).extracting(Configuration::getPath, Configuration::getContent).containsExactly(
            tuple("/config/tenants/A/a.yml", "a"),
            tuple("/config/tenants/B/b.yml", "b"),
            tuple("/config/tenants/A/c.yml", "c"));
        assertThat(savedUnder).containsExactly(TenantKey.SUPER.getValue());
        verify(lepManagementService).beginThreadContext();
    }

    @Test
    void shouldSaveUnderSenderTenantWhenAllUpdatesHaveOneTenant() {
        List<String> savedUnder = new ArrayList<>();
        doAnswer(invocation -> {
            savedUnder.add(TenantContextUtils.getRequiredTenantKeyValue(tenantContextHolder));
            return null;
        }).when(configurationService).saveConfigurations(anyList(), anyMap());

        processor.process(List.of(
            update("A", 1, "/config/tenants/A/a.yml", "a", null),
            update("A", 2, "/config/tenants/A/b.yml", "b", null)));

        assertThat(savedUnder).containsExactly("A");
    }

    @Test
    void shouldKeepLastContentOfSamePathBySendTime() {
        processor.process(List.of(
            update("A", 2, "/config/p.yml", "2", null),
            update("A", 1, "/config/p.yml", "1", null)));

        assertThat(savedConfigs()).extracting(Configuration::getPath, Configuration::getContent).containsExactly(
            tuple("/config/p.yml", "2"));
    }

    @Test
    void shouldSaveWithoutConfigHashCheck() {
        processor.process(List.of(
            update("A", 1, "/config/p.yml", "y", sha1Hex("x")),
            update("A", 2, "/config/q.yml", "q", sha1Hex("stale"))));

        assertThat(savedConfigs()).extracting(Configuration::getPath, Configuration::getContent).containsExactly(
            tuple("/config/p.yml", "y"),
            tuple("/config/q.yml", "q"));
        assertThat(savedHashes()).isEmpty();
    }

    @Test
    void shouldPropagateSaveFailure() {
        doThrow(new IllegalStateException("push rejected")).when(configurationService)
            .saveConfigurations(anyList(), anyMap());

        assertThatThrownBy(() -> processor.process(List.of(update("A", 1, "/config/q.yml", "q", null))))
            .hasMessage("push rejected");
    }

    @SuppressWarnings("unchecked")
    private List<Configuration> savedConfigs() {
        ArgumentCaptor<List<Configuration>> captor = ArgumentCaptor.forClass(List.class);
        verify(configurationService).saveConfigurations(captor.capture(), anyMap());
        return captor.getValue();
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> savedHashes() {
        ArgumentCaptor<Map<String, String>> captor = ArgumentCaptor.forClass(Map.class);
        verify(configurationService).saveConfigurations(anyList(), captor.capture());
        return captor.getValue();
    }

    private ConsumerRecord<String, String> update(String tenant, long timestamp, String path, String content,
                                                  String oldConfigHash) {
        ConfigQueueEvent event = ConfigQueueEvent.builder().eventId("event-" + offset).messageSource("entity")
            .tenantKey(tenant).eventType("UPDATE_CONFIG")
            .data(new ConfigurationUpdateMessage(path, content, oldConfigHash)).build();
        return new ConsumerRecord<>(TOPIC, 0, offset++, timestamp, TimestampType.CREATE_TIME, 0, 0,
            null, objectMapper.writeValueAsString(event), new RecordHeaders(), Optional.empty());
    }
}
