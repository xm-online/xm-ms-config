package com.icthh.xm.ms.configuration.repository.kafka;

import com.icthh.xm.commons.config.domain.ConfigQueueEvent;
import com.icthh.xm.commons.config.domain.Configuration;
import com.icthh.xm.commons.lep.api.LepEngineSession;
import com.icthh.xm.commons.lep.api.LepManagementService;
import com.icthh.xm.commons.logging.util.MdcUtils;
import com.icthh.xm.commons.request.XmPrivilegedRequestContext;
import com.icthh.xm.commons.request.XmRequestContextHolder;
import com.icthh.xm.commons.tenant.TenantContextHolder;
import com.icthh.xm.commons.tenant.TenantKey;
import com.icthh.xm.ms.configuration.domain.ConfigurationItem;
import com.icthh.xm.ms.configuration.repository.PersistenceConfigRepository;
import com.icthh.xm.ms.configuration.service.ConfigurationService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.NoSuchFileException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static com.icthh.xm.commons.tenant.TenantContextUtils.buildTenant;
import static com.icthh.xm.ms.configuration.config.RequestContextKeys.REQUEST_SOURCE_NAME;
import static com.icthh.xm.ms.configuration.config.RequestContextKeys.REQUEST_SOURCE_TYPE;
import static com.icthh.xm.ms.configuration.domain.RequestSourceType.CONFIG_QUEUE;
import static java.util.stream.Collectors.joining;
import static org.apache.commons.codec.digest.DigestUtils.sha1Hex;
import static org.apache.commons.lang3.StringUtils.isNotBlank;

/**
 * Saves the UPDATE_CONFIG events of one config_queue batch with one call of
 * {@link ConfigurationService#saveConfigurations}, so with one commit.
 */
@Slf4j
@Component
public class ConfigQueueBatchProcessor {

    private static final String UPDATE_CONFIG = "UPDATE_CONFIG";
    private static final Comparator<ConsumerRecord<String, String>> SEND_ORDER =
        Comparator.<ConsumerRecord<String, String>>comparingLong(ConsumerRecord::timestamp)
            .thenComparingInt(ConsumerRecord::partition)
            .thenComparingLong(ConsumerRecord::offset);

    private final ConfigurationService configurationService;
    private final PersistenceConfigRepository persistenceRepository;
    private final TenantContextHolder tenantContextHolder;
    private final XmRequestContextHolder requestContextHolder;
    private final LepManagementService lepManagementService;
    private final ObjectMapper objectMapper = JsonMapper.builder()
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .build();

    public ConfigQueueBatchProcessor(ConfigurationService configurationService,
                                     @Qualifier("configRepository") PersistenceConfigRepository persistenceRepository,
                                     TenantContextHolder tenantContextHolder,
                                     XmRequestContextHolder requestContextHolder,
                                     LepManagementService lepManagementService) {
        this.configurationService = configurationService;
        this.persistenceRepository = persistenceRepository;
        this.tenantContextHolder = tenantContextHolder;
        this.requestContextHolder = requestContextHolder;
        this.lepManagementService = lepManagementService;
    }

    /**
     * Saves the updates of the records in one commit; throws when they were not saved.
     * @param records the records of one batch, in any order
     */
    public void process(List<ConsumerRecord<String, String>> records) {
        MdcUtils.putRid();
        try {
            List<ConfigUpdate> updates = records.stream()
                .sorted(SEND_ORDER)
                .map(this::toUpdate)
                .flatMap(Optional::stream)
                .toList();
            log.info("Process config queue batch: records={}, updates={}", records.size(), updates.size());
            initRequestContext(updates);
            tenantContextHolder.getPrivilegedContext().execute(buildTenant(tenantOf(updates)), () -> save(updates));
        } finally {
            MdcUtils.removeRid();
            requestContextHolder.getPrivilegedContext().destroyCurrentContext();
        }
    }

    private Optional<ConfigUpdate> toUpdate(ConsumerRecord<String, String> record) {
        ConfigQueueEvent event = parse(record);
        if (event == null) {
            return Optional.empty();
        }
        if (!UPDATE_CONFIG.equalsIgnoreCase(event.getEventType())) {
            log.info("Config queue event ignored with type='{}', source='{}', event_id='{}'",
                event.getEventType(), event.getMessageSource(), event.getEventId());
            return Optional.empty();
        }
        if (!(event.getData() instanceof Map<?, ?> data)
            || !(data.get("path") instanceof String path)
            || !(data.get("content") instanceof String content)) {
            log.error("Message for queue: [{}] has missing or not text path or content: '{}'", record.topic(), record.value());
            return Optional.empty();
        }
        return Optional.of(new ConfigUpdate(path, content, Objects.toString(data.get("oldConfigHash"), null),
            event.getTenantKey(), event.getMessageSource(), event.getEventId()));
    }

    private ConfigQueueEvent parse(ConsumerRecord<String, String> record) {
        try {
            ConfigQueueEvent event = record.value() == null ? null
                : objectMapper.readValue(record.value(), ConfigQueueEvent.class);
            if (event == null) {
                log.error("Message for queue: [{}] has no value, offset {}", record.topic(), record.offset());
            }
            return event;
        } catch (JacksonException e) {
            log.error("Message for queue: [{}] has incorrect format: '{}' ", record.topic(), record.value(), e);
            return null;
        }
    }

    /**
     * The tenant of the senders when all updates came from one tenant, as one message was saved before,
     * otherwise the super tenant; the commit message names this tenant.
     */
    private static String tenantOf(List<ConfigUpdate> updates) {
        List<String> tenants = updates.stream()
            .map(ConfigUpdate::tenantKey)
            .filter(StringUtils::isNotBlank)
            .map(tenant -> tenant.toUpperCase(Locale.ROOT))
            .distinct()
            .toList();
        return tenants.size() == 1 ? tenants.getFirst() : TenantKey.SUPER.getValue();
    }

    private void initRequestContext(List<ConfigUpdate> updates) {
        XmPrivilegedRequestContext context = requestContextHolder.getPrivilegedContext();
        context.putValue(REQUEST_SOURCE_TYPE, CONFIG_QUEUE);
        String sources = updates.stream()
            .map(ConfigUpdate::source)
            .filter(Objects::nonNull)
            .distinct()
            .collect(joining(","));
        if (!sources.isEmpty()) {
            context.putValue(REQUEST_SOURCE_NAME, sources);
        }
    }

    private void save(List<ConfigUpdate> updates) {
        Map<String, String> currentContents = readCurrentContents(updates);
        Map<String, String> contents = new LinkedHashMap<>();
        Map<String, String> hashes = new HashMap<>();
        Set<String> pathsWithAcceptedUpdate = new HashSet<>();

        for (ConfigUpdate update : updates) {
            String path = update.path();
            if (!currentContents.containsKey(path)) {
                contents.put(path, update.content());
                continue;
            }
            String current = currentContents.get(path);
            boolean firstAccepted = !pathsWithAcceptedUpdate.contains(path);
            if (update.content().equals(current)) {
                log.info("Config queue update has the current content of path='{}', event_id='{}'", path, update.eventId());
            } else if (isNotBlank(update.oldConfigHash())
                && (current == null || !sha1Hex(current).equals(update.oldConfigHash()))) {
                log.warn("Config queue update dropped, the config was changed after the sender read it: "
                        + "path='{}', tenant='{}', source='{}', event_id='{}'",
                    path, update.tenantKey(), update.source(), update.eventId());
                continue;
            } else if (firstAccepted && isNotBlank(update.oldConfigHash())) {
                hashes.put(path, update.oldConfigHash());
            }
            pathsWithAcceptedUpdate.add(path);
            currentContents.put(path, update.content());
            contents.put(path, update.content());
        }

        if (contents.isEmpty()) {
            log.info("Config queue batch has no configuration to save");
            return;
        }
        List<Configuration> configurations = new ArrayList<>();
        contents.forEach((path, content) -> configurations.add(new Configuration(path, content)));
        try (LepEngineSession ignored = lepManagementService.beginThreadContext()) {
            configurationService.saveConfigurations(configurations, hashes);
        }
        log.info("Config queue batch saved: configurations={}", configurations.size());
    }

    private Map<String, String> readCurrentContents(List<ConfigUpdate> updates) {
        Map<String, String> currentContents = new HashMap<>();
        updates.stream()
            .filter(update -> isNotBlank(update.oldConfigHash()))
            .map(ConfigUpdate::path)
            .distinct()
            .forEach(path -> currentContents.put(path, readCurrentContent(path)));
        return currentContents;
    }

    private String readCurrentContent(String path) {
        try {
            ConfigurationItem item = persistenceRepository.find(path);
            return item.getData() == null ? null : item.getData().getContent();
        } catch (Exception e) {
            if (ExceptionUtils.indexOfType(e, NoSuchFileException.class) >= 0) {
                return null;
            }
            throw e;
        }
    }

    private record ConfigUpdate(String path, String content, String oldConfigHash,
                                String tenantKey, String source, String eventId) {
    }
}
