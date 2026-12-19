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
import com.icthh.xm.ms.configuration.domain.ConfigVersion;
import com.icthh.xm.ms.configuration.domain.ConfigurationItem;
import com.icthh.xm.ms.configuration.domain.RequestSourceType;
import com.icthh.xm.ms.configuration.repository.PersistenceConfigRepository;
import com.icthh.xm.ms.configuration.service.ConfigurationService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.NoSuchFileException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.icthh.xm.ms.configuration.config.RequestContextKeys.REQUEST_SOURCE_NAME;
import static com.icthh.xm.ms.configuration.config.RequestContextKeys.REQUEST_SOURCE_TYPE;
import static org.apache.commons.codec.digest.DigestUtils.sha1Hex;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConfigQueueBatchProcessorUnitTest {

    private static final String TOPIC = "config_queue";

    private final ObjectMapper objectMapper = JsonMapper.builder().build();
    private final ConfigurationService configurationService = mock(ConfigurationService.class);
    private final PersistenceConfigRepository persistenceRepository = mock(PersistenceConfigRepository.class);
    private final TenantContextHolder tenantContextHolder = new DefaultTenantContextHolder();
    private final XmRequestContextHolder requestContextHolder = new PrototypeXmRequestContextHolder();
    private final LepManagementService lepManagementService = mock(LepManagementService.class);

    private ConfigQueueBatchProcessor processor;
    private long offset;

    @BeforeEach
    void setUp() {
        processor = new ConfigQueueBatchProcessor(configurationService, persistenceRepository, tenantContextHolder,
            requestContextHolder, lepManagementService);
    }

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
            update(0, 1, "entity", "/config/tenants/A/a.yml", "a", null),
            update("B", 0, 2, "uaa", "/config/tenants/B/b.yml", "b", null),
            update(1, 3, "entity", "/config/tenants/A/c.yml", "c", null)));

        assertThat(savedConfigs()).extracting(Configuration::getPath, Configuration::getContent).containsExactly(
            tuple("/config/tenants/A/a.yml", "a"),
            tuple("/config/tenants/B/b.yml", "b"),
            tuple("/config/tenants/A/c.yml", "c"));
        assertThat(savedHashes()).isEmpty();
        assertThat(savedUnder).containsExactly(TenantKey.SUPER.getValue(), RequestSourceType.CONFIG_QUEUE.toString(), "entity,uaa");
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
            update("a", 0, 1, "entity", "/config/tenants/A/a.yml", "a", null),
            update("A", 0, 2, "uaa", "/config/tenants/A/b.yml", "b", null)));

        assertThat(savedUnder).containsExactly("A");
    }

    @Test
    void shouldKeepLastContentOfSamePath() {
        processor.process(List.of(
            update(1, 2, "entity", "/config/p.yml", "2", null),
            update(0, 1, "entity", "/config/p.yml", "1", null)));

        assertThat(savedConfigs()).extracting(Configuration::getPath, Configuration::getContent).containsExactly(
            tuple("/config/p.yml", "2"));
    }

    @Test
    void shouldDropUpdateWithStaleHash() {
        currentContent("/config/p.yml", "x");

        processor.process(List.of(
            update(0, 1, "entity", "/config/p.yml", "y", sha1Hex("stale")),
            update(0, 2, "entity", "/config/q.yml", "q", null)));

        assertThat(savedConfigs()).extracting(Configuration::getPath, Configuration::getContent).containsExactly(
            tuple("/config/q.yml", "q"));
        assertThat(savedHashes()).isEmpty();
    }

    @Test
    void shouldAcceptHashChainInsideBatch() {
        currentContent("/config/p.yml", "x");

        processor.process(List.of(
            update(0, 1, "entity", "/config/p.yml", "y", sha1Hex("x")),
            update(0, 2, "entity", "/config/p.yml", "z", sha1Hex("y"))));

        assertThat(savedConfigs()).extracting(Configuration::getPath, Configuration::getContent).containsExactly(
            tuple("/config/p.yml", "z"));
        assertThat(savedHashes()).containsExactly(Map.entry("/config/p.yml", sha1Hex("x")));
    }

    @Test
    void shouldAcceptUpdateWhoseContentIsAlreadyCurrent() {
        currentContent("/config/p.yml", "y");

        processor.process(List.of(update(0, 1, "entity", "/config/p.yml", "y", sha1Hex("x"))));

        assertThat(savedConfigs()).extracting(Configuration::getPath, Configuration::getContent).containsExactly(
            tuple("/config/p.yml", "y"));
        assertThat(savedHashes()).isEmpty();
    }

    @Test
    void shouldDropHashedUpdateOfMissingFile() {
        when(persistenceRepository.find("/config/missing.yml")).thenAnswer(invocation -> {
            throw new NoSuchFileException("/config/missing.yml");
        });

        processor.process(List.of(
            update(0, 1, "entity", "/config/missing.yml", "y", sha1Hex("x")),
            update(0, 2, "entity", "/config/q.yml", "q", null)));

        assertThat(savedConfigs()).extracting(Configuration::getPath, Configuration::getContent).containsExactly(
            tuple("/config/q.yml", "q"));
    }

    @Test
    void shouldSkipNotUpdateConfigAndMalformedRecords() {
        processor.process(List.of(
            event(0, 1, ConfigQueueEvent.builder().eventId("1").messageSource("entity").tenantKey("A")
                .eventType("OTHER").data(Map.of("path", "/config/o.yml", "content", "o")).build()),
            record(0, 2, "not a json"),
            event(0, 3, ConfigQueueEvent.builder().eventId("3").messageSource("entity").tenantKey("A")
                .eventType("UPDATE_CONFIG").data(Map.of("path", "/config/no-content.yml")).build()),
            event(0, 4, ConfigQueueEvent.builder().eventId("4").messageSource("entity").tenantKey("A")
                .eventType("UPDATE_CONFIG").data(List.of()).build()),
            record(0, 5, null),
            record(0, 6, "null"),
            event(0, 7, ConfigQueueEvent.builder().eventId("7").messageSource("entity").tenantKey("A")
                .eventType("UPDATE_CONFIG").data(Map.of("path", "/config/map.yml", "content", Map.of("a", "b"))).build()),
            event(0, 8, ConfigQueueEvent.builder().eventId("8").messageSource("entity").tenantKey("A")
                .eventType("UPDATE_CONFIG").data(Map.of("path", 42, "content", "x")).build()),
            update(0, 9, "entity", "/config/valid.yml", "valid", null)));

        assertThat(savedConfigs()).extracting(Configuration::getPath, Configuration::getContent)
            .containsExactly(tuple("/config/valid.yml", "valid"));
    }

    @Test
    void shouldPropagateSaveFailure() {
        IllegalStateException failure = new IllegalStateException("push rejected");
        doThrow(failure).when(configurationService).saveConfigurations(anyList(), anyMap());
        List<ConsumerRecord<String, String>> records = List.of(update(0, 1, "entity", "/config/q.yml", "q", null));

        assertSame(failure, assertThrows(IllegalStateException.class, () -> processor.process(records)));
    }

    private void currentContent(String path, String content) {
        when(persistenceRepository.find(path))
            .thenReturn(new ConfigurationItem(new ConfigVersion("commit"), new Configuration(path, content)));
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

    private ConsumerRecord<String, String> update(int partition, long timestamp, String source, String path,
                                                  String content, String oldConfigHash) {
        return update("A", partition, timestamp, source, path, content, oldConfigHash);
    }

    private ConsumerRecord<String, String> update(String tenant, int partition, long timestamp, String source,
                                                  String path, String content, String oldConfigHash) {
        Map<String, String> data = new HashMap<>();
        data.put("path", path);
        data.put("content", content);
        data.put("oldConfigHash", oldConfigHash);
        return event(partition, timestamp, ConfigQueueEvent.builder().eventId("event-" + offset).messageSource(source)
            .tenantKey(tenant).eventType("UPDATE_CONFIG").startDate(Instant.now()).data(data).build());
    }

    private ConsumerRecord<String, String> event(int partition, long timestamp, ConfigQueueEvent event) {
        return record(partition, timestamp, objectMapper.writeValueAsString(event));
    }

    private ConsumerRecord<String, String> record(int partition, long timestamp, String value) {
        return new ConsumerRecord<>(TOPIC, partition, offset++, timestamp, TimestampType.CREATE_TIME, 0, 0,
            null, value, new RecordHeaders(), Optional.empty());
    }
}
