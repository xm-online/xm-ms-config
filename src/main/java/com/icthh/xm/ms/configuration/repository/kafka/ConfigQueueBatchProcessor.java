package com.icthh.xm.ms.configuration.repository.kafka;

import com.icthh.xm.commons.config.client.repository.message.ConfigurationUpdateMessage;
import com.icthh.xm.commons.config.domain.Configuration;
import com.icthh.xm.commons.lep.api.LepEngineSession;
import com.icthh.xm.commons.lep.api.LepManagementService;
import com.icthh.xm.commons.logging.util.MdcUtils;
import com.icthh.xm.commons.tenant.TenantContextHolder;
import com.icthh.xm.commons.tenant.TenantKey;
import com.icthh.xm.ms.configuration.service.ConfigurationService;
import lombok.RequiredArgsConstructor;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.stereotype.Component;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.icthh.xm.commons.tenant.TenantContextUtils.buildTenant;
import static java.util.Comparator.comparingLong;
import static java.util.stream.Collectors.toMap;
import static java.util.stream.Collectors.toSet;

/**
 * Saves the UPDATE_CONFIG events of one config_queue batch with one commit, without the config hash check:
 * the last content of a path wins.
 */
@Component
@RequiredArgsConstructor
public class ConfigQueueBatchProcessor {

    private final ConfigurationService configurationService;
    private final TenantContextHolder tenantContextHolder;
    private final LepManagementService lepManagementService;
    private final ObjectMapper objectMapper = JsonMapper.builder()
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .build();

    public void process(List<ConsumerRecord<String, String>> records) {
        List<UpdateConfigEvent> events = records.stream()
            .sorted(comparingLong(ConsumerRecord::timestamp))
            .map(record -> objectMapper.readValue(record.value(), UpdateConfigEvent.class))
            .toList();
        List<Configuration> configs = List.copyOf(events.stream()
            .map(UpdateConfigEvent::data)
            .collect(toMap(ConfigurationUpdateMessage::getPath,
                update -> new Configuration(update.getPath(), update.getContent()),
                (first, last) -> last, LinkedHashMap::new))
            .values());
        MdcUtils.putRid();
        try {
            tenantContextHolder.getPrivilegedContext().execute(buildTenant(tenantOf(events)), () -> {
                try (LepEngineSession ignored = lepManagementService.beginThreadContext()) {
                    configurationService.saveConfigurations(configs, Map.of());
                }
            });
        } finally {
            MdcUtils.removeRid();
        }
    }

    /**
     * The tenant of the senders when all updates came from one tenant, otherwise the super tenant.
     */
    private static String tenantOf(List<UpdateConfigEvent> events) {
        Set<String> tenants = events.stream().map(event -> event.tenantKey().toUpperCase()).collect(toSet());
        return tenants.size() == 1 ? tenants.iterator().next() : TenantKey.SUPER.getValue();
    }

    /**
     * The UPDATE_CONFIG event that XmMsConfigCommonConfigRepository of xm-commons sends to config_queue.
     */
    private record UpdateConfigEvent(String tenantKey, ConfigurationUpdateMessage data) {
    }
}
