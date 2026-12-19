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
import com.icthh.xm.ms.configuration.service.ConcurrentConfigModificationException;
import com.icthh.xm.ms.configuration.service.ConfigurationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.icthh.xm.commons.tenant.TenantContextUtils.buildTenant;
import static com.icthh.xm.ms.configuration.config.RequestContextKeys.REQUEST_SOURCE_NAME;
import static com.icthh.xm.ms.configuration.config.RequestContextKeys.REQUEST_SOURCE_TYPE;
import static com.icthh.xm.ms.configuration.domain.RequestSourceType.CONFIG_QUEUE;
import static java.util.Comparator.comparingLong;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toSet;
import static org.apache.commons.codec.digest.DigestUtils.sha1Hex;
import static org.apache.commons.lang3.StringUtils.isNotBlank;

/**
 * Saves the UPDATE_CONFIG events of one config_queue batch with one commit.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ConfigQueueBatchProcessor {

    private static final String UPDATE_CONFIG = "UPDATE_CONFIG";

    private final ConfigurationService configurationService;
    private final TenantContextHolder tenantContextHolder;
    private final XmRequestContextHolder requestContextHolder;
    private final LepManagementService lepManagementService;
    private final ObjectMapper objectMapper = JsonMapper.builder()
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .build();

    public void process(List<ConsumerRecord<String, String>> records) {
        List<ConfigUpdate> updates = records.stream()
            .sorted(comparingLong(ConsumerRecord::timestamp))
            .map(this::toUpdate)
            .filter(Objects::nonNull)
            .toList();
        if (updates.isEmpty()) {
            return;
        }
        MdcUtils.putRid();
        XmPrivilegedRequestContext requestContext = requestContextHolder.getPrivilegedContext();
        requestContext.putValue(REQUEST_SOURCE_TYPE, CONFIG_QUEUE);
        requestContext.putValue(REQUEST_SOURCE_NAME,
            updates.stream().map(ConfigUpdate::source).distinct().collect(joining(",")));
        try {
            tenantContextHolder.getPrivilegedContext().execute(buildTenant(tenantOf(updates)), () -> {
                try (LepEngineSession ignored = lepManagementService.beginThreadContext()) {
                    save(updates);
                }
            });
        } finally {
            MdcUtils.removeRid();
            requestContext.destroyCurrentContext();
        }
    }

    private ConfigUpdate toUpdate(ConsumerRecord<String, String> record) {
        try {
            ConfigQueueEvent event = objectMapper.readValue(record.value(), ConfigQueueEvent.class);
            if (!UPDATE_CONFIG.equalsIgnoreCase(event.getEventType())) {
                log.info("Config event ignored with type='{}', source='{}', event_id='{}'",
                    event.getEventType(), event.getMessageSource(), event.getEventId());
                return null;
            }
            if (!(event.getData() instanceof Map<?, ?> data) || data.get("path") == null || data.get("content") == null) {
                log.error("Message for queue: [{}] has missing or null values: '{}'", record.topic(), record.value());
                return null;
            }
            return new ConfigUpdate((String) data.get("path"), (String) data.get("content"),
                (String) data.get("oldConfigHash"), event.getTenantKey(), event.getMessageSource());
        } catch (JacksonException e) {
            log.error("Message for queue: [{}] has incorrect format: '{}' ", record.topic(), record.value(), e);
            return null;
        }
    }

    /**
     * The tenant of the senders when all updates came from one tenant, otherwise the super tenant.
     */
    private static String tenantOf(List<ConfigUpdate> updates) {
        Set<String> tenants = updates.stream().map(update -> update.tenant().toUpperCase()).collect(toSet());
        return tenants.size() == 1 ? tenants.iterator().next() : TenantKey.SUPER.getValue();
    }

    private void save(List<ConfigUpdate> updates) {
        Map<String, Configuration> configs = new LinkedHashMap<>();
        Map<String, String> hashes = new HashMap<>();
        for (ConfigUpdate update : updates) {
            // the first update of a path is checked by the repository, the next ones against the update before them
            Configuration previous = configs.get(update.path());
            String hash = update.oldConfigHash();
            if (previous != null && isNotBlank(hash) && !hash.equals(sha1Hex(previous.getContent()))) {
                log.warn("Config queue update of {} is dropped: the config was changed after it was read", update.path());
                continue;
            }
            if (previous == null && isNotBlank(hash)) {
                hashes.put(update.path(), hash);
            }
            configs.put(update.path(), new Configuration(update.path(), update.content()));
        }
        try {
            configurationService.saveConfigurations(List.copyOf(configs.values()), hashes);
        } catch (ConcurrentConfigModificationException e) {
            log.warn("Config queue batch has a config changed after it was read, the configs are saved one by one");
            configs.values().forEach(config -> saveOne(config, hashes.get(config.getPath())));
        }
    }

    private void saveOne(Configuration config, String oldConfigHash) {
        try {
            configurationService.updateConfiguration(config, oldConfigHash);
        } catch (ConcurrentConfigModificationException e) {
            log.warn("Config queue update of {} is dropped: the config was changed after it was read", config.getPath());
        }
    }

    private record ConfigUpdate(String path, String content, String oldConfigHash, String tenant, String source) {
    }
}
