package com.icthh.xm.ms.configuration.repository.kafka;

import com.icthh.xm.commons.config.domain.ConfigQueueEvent;
import com.icthh.xm.commons.config.domain.Configuration;
import com.icthh.xm.commons.lep.api.LepManagementService;
import com.icthh.xm.commons.request.XmRequestContextHolder;
import com.icthh.xm.commons.request.internal.PrototypeXmRequestContextHolder;
import com.icthh.xm.commons.tenant.TenantContextHolder;
import com.icthh.xm.commons.tenant.TenantContextUtils;
import com.icthh.xm.commons.tenant.TenantKey;
import com.icthh.xm.commons.tenant.internal.DefaultTenantContextHolder;
import com.icthh.xm.ms.configuration.domain.RequestSourceType;
import com.icthh.xm.ms.configuration.service.ConcurrentConfigModificationException;
import com.icthh.xm.ms.configuration.service.ConfigurationService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.icthh.xm.ms.configuration.config.RequestContextKeys.REQUEST_SOURCE_NAME;
import static com.icthh.xm.ms.configuration.config.RequestContextKeys.REQUEST_SOURCE_TYPE;
import static org.apache.commons.codec.digest.DigestUtils.sha1Hex;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class ConfigQueueBatchProcessorUnitTest {

    private static final String TOPIC = "config_queue";

    private final ObjectMapper objectMapper = JsonMapper.builder().build();
    private final ConfigurationService configurationService = mock(ConfigurationService.class);
    private final TenantContextHolder tenantContextHolder = new DefaultTenantContextHolder();
    private final XmRequestContextHolder requestContextHolder = new PrototypeXmRequestContextHolder();
    private final LepManagementService lepManagementService = mock(LepManagementService.class);
    private final ConfigQueueBatchProcessor processor = new ConfigQueueBatchProcessor(configurationService,
        tenantContextHolder, requestContextHolder, lepManagementService);

    private long offset;

    @Test
    void shouldSaveAllUpdatesOfBatchInOneCall() {
        List<String> savedUnder = new ArrayList<>();
        doAnswer(invocation -> {
            savedUnder.add(TenantContextUtils.getRequiredTenantKeyValue(tenantContextHolder));
            savedUnder.add(String.valueOf(requestContextHolder.getContext().getValue(REQUEST_SOURCE_TYPE, Object.class)));
            savedUnder.add(requestContextHolder.getContext().getValue(REQUEST_SOURCE_NAME, String.class));
            return null;
        }).when(configurationService).saveConfigurations(anyList(), anyMap());

        processor.process(List.of(
            update("A", 1, "entity", "/config/tenants/A/a.yml", "a", null),
            update("B", 2, "uaa", "/config/tenants/B/b.yml", "b", null),
            update("A", 3, "entity", "/config/tenants/A/c.yml", "c", null)));

        assertThat(savedConfigs()).extracting(Configuration::getPath, Configuration::getContent).containsExactly(
            tuple("/config/tenants/A/a.yml", "a"),
            tuple("/config/tenants/B/b.yml", "b"),
            tuple("/config/tenants/A/c.yml", "c"));
        assertThat(savedHashes()).isEmpty();
        assertThat(savedUnder).containsExactly(TenantKey.SUPER.getValue(), RequestSourceType.CONFIG_QUEUE.toString(),
            "entity,uaa");
        verify(lepManagementService).beginThreadContext();
        assertThat(requestContextHolder.getContext().containsKey(REQUEST_SOURCE_TYPE)).isFalse();
    }

    @Test
    void shouldSaveUnderSenderTenantWhenAllUpdatesHaveOneTenant() {
        List<String> savedUnder = new ArrayList<>();
        doAnswer(invocation -> {
            savedUnder.add(TenantContextUtils.getRequiredTenantKeyValue(tenantContextHolder));
            return null;
        }).when(configurationService).saveConfigurations(anyList(), anyMap());

        processor.process(List.of(
            update("a", 1, "entity", "/config/tenants/A/a.yml", "a", null),
            update("A", 2, "uaa", "/config/tenants/A/b.yml", "b", null)));

        assertThat(savedUnder).containsExactly("A");
    }

    @Test
    void shouldKeepLastContentOfSamePathBySendTime() {
        processor.process(List.of(
            update("A", 2, "entity", "/config/p.yml", "2", null),
            update("A", 1, "entity", "/config/p.yml", "1", null)));

        assertThat(savedConfigs()).extracting(Configuration::getPath, Configuration::getContent).containsExactly(
            tuple("/config/p.yml", "2"));
    }

    @Test
    void shouldPassHashOfFirstUpdateOfPathToRepository() {
        processor.process(List.of(
            update("A", 1, "entity", "/config/p.yml", "y", sha1Hex("x")),
            update("A", 2, "entity", "/config/p.yml", "z", sha1Hex("y"))));

        assertThat(savedConfigs()).extracting(Configuration::getPath, Configuration::getContent).containsExactly(
            tuple("/config/p.yml", "z"));
        assertThat(savedHashes()).containsExactly(Map.entry("/config/p.yml", sha1Hex("x")));
    }

    @Test
    void shouldDropUpdateReadBeforePreviousUpdateOfBatch() {
        processor.process(List.of(
            update("A", 1, "entity", "/config/p.yml", "y", sha1Hex("x")),
            update("A", 2, "entity", "/config/p.yml", "w", sha1Hex("x"))));

        assertThat(savedConfigs()).extracting(Configuration::getPath, Configuration::getContent).containsExactly(
            tuple("/config/p.yml", "y"));
    }

    @Test
    void shouldSaveOneByOneWhenRepositoryFindsChangedConfig() {
        doThrow(new ConcurrentConfigModificationException()).when(configurationService)
            .saveConfigurations(anyList(), anyMap());
        doThrow(new ConcurrentConfigModificationException()).when(configurationService)
            .updateConfiguration(eq(new Configuration("/config/p.yml", "y")), eq(sha1Hex("stale")));

        processor.process(List.of(
            update("A", 1, "entity", "/config/p.yml", "y", sha1Hex("stale")),
            update("A", 2, "entity", "/config/q.yml", "q", null)));

        verify(configurationService).updateConfiguration(new Configuration("/config/p.yml", "y"), sha1Hex("stale"));
        verify(configurationService).updateConfiguration(new Configuration("/config/q.yml", "q"), null);
    }

    @Test
    void shouldSkipNotUpdateConfigAndMalformedRecords() {
        processor.process(List.of(
            event(1, ConfigQueueEvent.builder().eventId("1").messageSource("entity").tenantKey("A")
                .eventType("OTHER").data(Map.of("path", "/config/o.yml", "content", "o")).build()),
            record(2, "not a json"),
            event(3, ConfigQueueEvent.builder().eventId("3").messageSource("entity").tenantKey("A")
                .eventType("UPDATE_CONFIG").data(Map.of("path", "/config/no-content.yml")).build()),
            event(4, ConfigQueueEvent.builder().eventId("4").messageSource("entity").tenantKey("A")
                .eventType("UPDATE_CONFIG").data(List.of()).build()),
            update("A", 5, "entity", "/config/valid.yml", "valid", null)));

        assertThat(savedConfigs()).extracting(Configuration::getPath, Configuration::getContent)
            .containsExactly(tuple("/config/valid.yml", "valid"));
    }

    @Test
    void shouldNotSaveBatchWithoutUpdates() {
        processor.process(List.of(record(1, "not a json")));

        verifyNoInteractions(configurationService);
    }

    @Test
    void shouldPropagateSaveFailure() {
        doThrow(new IllegalStateException("push rejected")).when(configurationService)
            .saveConfigurations(anyList(), anyMap());

        assertThatThrownBy(() -> processor.process(List.of(update("A", 1, "entity", "/config/q.yml", "q", null))))
            .hasMessage("push rejected");
    }

    @SuppressWarnings("unchecked")
    private List<Configuration> savedConfigs() {
        ArgumentCaptor<List<Configuration>> captor = ArgumentCaptor.forClass(List.class);
        verify(configurationService).saveConfigurations(captor.capture(), any());
        return captor.getValue();
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> savedHashes() {
        ArgumentCaptor<Map<String, String>> captor = ArgumentCaptor.forClass(Map.class);
        verify(configurationService).saveConfigurations(anyList(), captor.capture());
        return captor.getValue();
    }

    private ConsumerRecord<String, String> update(String tenant, long timestamp, String source, String path,
                                                  String content, String oldConfigHash) {
        Map<String, String> data = new HashMap<>();
        data.put("path", path);
        data.put("content", content);
        data.put("oldConfigHash", oldConfigHash);
        return event(timestamp, ConfigQueueEvent.builder().eventId("event-" + offset).messageSource(source)
            .tenantKey(tenant).eventType("UPDATE_CONFIG").data(data).build());
    }

    private ConsumerRecord<String, String> event(long timestamp, ConfigQueueEvent event) {
        return record(timestamp, objectMapper.writeValueAsString(event));
    }

    private ConsumerRecord<String, String> record(long timestamp, String value) {
        return new ConsumerRecord<>(TOPIC, 0, offset++, timestamp, TimestampType.CREATE_TIME, 0, 0,
            null, value, new RecordHeaders(), Optional.empty());
    }
}
