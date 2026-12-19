package com.icthh.xm.ms.configuration.config;

import com.icthh.xm.commons.config.XmCommonsApplicationProperties;
import static java.util.Collections.emptySet;

import com.icthh.xm.commons.lep.TenantScriptStorage;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Properties specific to JHipster.
 * <p>
 * Properties are configured in the application.yml file.
 */
@ConfigurationProperties(prefix = "application", ignoreUnknownFields = false)
@Getter
@Setter
public class ApplicationProperties extends XmCommonsApplicationProperties {

    private GitProperties git;
    private final Retry retry = new Retry();
    private final Retry configQueueRetry = new Retry();
    private final ConfigQueueBatch configQueueBatch = new ConfigQueueBatch();

    private Boolean adminApiRestrictionEnabled;
    private String configPublicKey;
    private List<String> superTenantsList;
    private List<String> tenantIgnoredPathList = Collections.emptyList();
    private List<String> binaryFileTypes = Collections.emptyList();
    private boolean kafkaEnabled;
    private String kafkaSystemQueue;
    private String kafkaInMemoryConfigTopic;
    private Integer kafkaMetadataMaxAge;
    private boolean updateConfigAvailable = true;
    private boolean updateConfigInMemoryAvailable = true;

    private Boolean envConfigExternalizationEnabled;
    private Integer updateConfigWaitTimeSecond = 120;
    private Integer versionCacheMaxSize = 100;
    private Boolean sendRefreshOnStartup;
    private Integer jwkUpdateDebounceSeconds = 30;

    private Set<String> envExternalizationBlacklist = emptySet();

    @Getter
    @Setter
    public static class GitProperties {

        private String uri;
        private String login;
        private String password;
        private String branchName;
        private Integer depth = -1;
        private Integer maxWaitTimeSecond = 30;
        private Boolean cloneRepositoryOnUpdate = false;
        private SshProperties ssh = new SshProperties();

        @Getter
        @Setter
        public static class SshProperties {
            private boolean enabled;
            private String privateKey;
            private String passPhrase;
            private boolean acceptUnknownHost;
            private String knownHosts;
        }
    }

    @Getter
    @Setter
    public static class Retry {

        private int maxAttempts;
        private long delay;
        private int multiplier;
    }

    @Getter
    @Setter
    public static class ConfigQueueBatch {

        private Duration window = Duration.ofSeconds(5);
        /**
         * Empty means the config queue topic name with the suffix _dead_queue.
         */
        private String deadLetterTopic;
        private Duration maxPollInterval = Duration.ofMinutes(30);
    }

    private LepProperties lep;

    @Getter
    @Setter
    public static class LepProperties {
        private TenantScriptStorage tenantScriptStorage;
        private Boolean processorEnabled;
    }

    private ConfigRepository configRepository = new ConfigRepository();

    @Getter
    @Setter
    public static class ConfigRepository {

        private String mode = "GIT";
        private S3 s3 = new S3();
        private FileProperties file = new FileProperties();
    }

    @Getter
    @Setter
    public static class FileProperties {

        /** Directory that CONTAINS the {@code config} folder (mirrors the Git layout). */
        private String path;
        /** Debounce window for batching filesystem change events, in seconds. */
        private Integer debounceTime = 2;
        /** When true the folder is managed externally and write operations are rejected. */
        private boolean readOnly = false;
    }

    @Getter
    @Setter
    public static class S3 {

        private String endpoint;
        private String accessKey;
        private String secretKey;
        private String region;
        private String bucket;
        private String configPath;
        private Boolean pathStyleAccess;
        private S3Rules rules = new S3Rules();

    }

    @Getter
    @Setter
    public static class S3Rules {
        private List<String> includePaths = Collections.emptyList();
        private List<String> excludePaths = Collections.emptyList();
    }

    private List<String> excludeConfigPatterns;
    private Boolean roleNameProcessorDisabled;
    private final TenantConfigExternalization tenantConfigExternalization = new TenantConfigExternalization();

    @Getter
    @Setter
    public static class TenantConfigExternalization {
        private boolean logValues;
    }

}
