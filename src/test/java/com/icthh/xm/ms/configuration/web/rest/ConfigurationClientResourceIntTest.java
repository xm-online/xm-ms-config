package com.icthh.xm.ms.configuration.web.rest;

import org.junit.BeforeClass;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.extension.ExtendWith;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import com.icthh.xm.commons.config.domain.Configuration;
import com.icthh.xm.commons.i18n.error.web.ExceptionTranslator;
import com.icthh.xm.commons.tenant.TenantContextHolder;
import com.icthh.xm.commons.tenant.TenantContextUtils;
import com.icthh.xm.ms.configuration.AbstractSpringBootTest;
import com.icthh.xm.ms.configuration.service.ConfigurationService;
import com.icthh.xm.ms.configuration.service.TenantAliasTreeService;
import lombok.SneakyThrows;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;
import uk.org.webcompere.systemstubs.environment.EnvironmentVariables;
import uk.org.webcompere.systemstubs.jupiter.SystemStub;
import uk.org.webcompere.systemstubs.jupiter.SystemStubsExtension;

import static com.icthh.xm.ms.configuration.config.Constants.API_PREFIX;
import static com.icthh.xm.ms.configuration.config.Constants.CONFIG;
import static com.icthh.xm.ms.configuration.config.Constants.INMEMORY;
import static com.icthh.xm.ms.configuration.config.Constants.PROFILE;
import static com.icthh.xm.ms.configuration.config.Constants.TENANTS;
import static com.icthh.xm.ms.configuration.service.TenantAliasTreeService.TENANT_ALIAS_CONFIG;
import static com.icthh.xm.ms.configuration.utils.RequestContextUtils.OLD_CONFIG_HASH;
import static com.icthh.xm.ms.configuration.web.rest.TestUtil.loadFile;
import static org.apache.commons.codec.digest.DigestUtils.sha1Hex;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultHandlers.print;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(SystemStubsExtension.class)
@WithMockUser(authorities = {"SUPER-ADMIN"})
@TestPropertySource(properties = "application.env-config-externalization-enabled=true")
public class ConfigurationClientResourceIntTest extends AbstractSpringBootTest {

    public static final String TENANT_NAME = "LIFETENANT";

    @SystemStub
    private static final EnvironmentVariables environmentVariables = new EnvironmentVariables();

    @Autowired
    private ConfigurationClientResource configurationClientResource;

    @Autowired
    private ConfigurationAdminResource configurationAdminResource;

    @Autowired
    private ExceptionTranslator exceptionTranslator;

    @Autowired
    private TenantContextHolder tenantContextHolder;

    private MockMvc mockMvc;

    @Autowired
    private TenantAliasTreeService tenantAliasService;

    @Autowired
    ConfigurationService configurationService;

    @BeforeEach
    public void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(configurationClientResource, configurationAdminResource)
            .setControllerAdvice(exceptionTranslator)
            .build();
        TenantContextUtils.setTenant(tenantContextHolder, TENANT_NAME);
    }

    @BeforeAll
    public static void beforeClass() {
        environmentVariables.set("VARIABLE_FOR_REPLACE", "expectedValue");
    }

    @Test
    @SneakyThrows
    public void testAddSetTenantPath() {
        mockMvc.perform(post(API_PREFIX + PROFILE + "/folder/subfolder/documentname")
                .content("some content 78342578956234789562378946589237465892346576")
                .contentType(MediaType.TEXT_PLAIN))
                .andExpect(status().is2xxSuccessful());
        mockMvc.perform(get(API_PREFIX + CONFIG + TENANTS + "/" + TENANT_NAME + "/folder/subfolder/documentname")
                .contentType(MediaType.TEXT_PLAIN))
                .andExpect(content().string("some content 78342578956234789562378946589237465892346576"))
                .andExpect(status().is2xxSuccessful());
    }

    @Test
    @SneakyThrows
    public void testAddDocument() {
        mockMvc.perform(post(API_PREFIX + PROFILE + "/folder/subfolder/documentname")
                    .content("some content")
                    .contentType(MediaType.TEXT_PLAIN))
                .andExpect(status().is2xxSuccessful());
        mockMvc.perform(get(API_PREFIX + PROFILE + "/folder/subfolder/documentname")
                .contentType(MediaType.TEXT_PLAIN))
                .andExpect(content().string("some content"))
                .andExpect(status().is2xxSuccessful());
    }

    @Test
    @SneakyThrows
    public void testUpdateDocument() {
        mockMvc.perform(post(API_PREFIX + PROFILE + "/folder/subfolder/documentname2")
                .content("some content")
                .contentType(MediaType.TEXT_PLAIN))
                .andExpect(status().is2xxSuccessful());
        mockMvc.perform(put(API_PREFIX + PROFILE + "/folder/subfolder/documentname2")
                .content("some content 2")
                .contentType(MediaType.TEXT_PLAIN))
                .andExpect(status().is2xxSuccessful());
        mockMvc.perform(get(API_PREFIX + PROFILE + "/folder/subfolder/documentname2")
                .contentType(MediaType.TEXT_PLAIN))
                .andExpect(content().string("some content 2"))
                .andExpect(status().is2xxSuccessful());
    }

    @Test
    @SneakyThrows
    public void testUpdateDocumentWithHash() {
        String content = "some content";
        mockMvc.perform(post(API_PREFIX + PROFILE + "/folder/subfolder/documentname2")
                .content(content)
                .contentType(MediaType.TEXT_PLAIN))
                .andExpect(status().is2xxSuccessful());
        mockMvc.perform(put(API_PREFIX + PROFILE + "/folder/subfolder/documentname2?" + OLD_CONFIG_HASH + "=" + sha1Hex(content))
                .content("some content 2")
                .contentType(MediaType.TEXT_PLAIN))
                .andExpect(status().is2xxSuccessful());
        mockMvc.perform(get(API_PREFIX + PROFILE + "/folder/subfolder/documentname2")
                .contentType(MediaType.TEXT_PLAIN))
                .andExpect(content().string("some content 2"))
                .andExpect(status().is2xxSuccessful());
    }

    @Test
    @SneakyThrows
    public void testUpdateDocumentWithUncorrectHash() {
        String content = "some content";
        mockMvc.perform(post(API_PREFIX + PROFILE + "/folder/subfolder/documentname2")
                .content(content)
                .contentType(MediaType.TEXT_PLAIN))
                .andExpect(status().is2xxSuccessful());
        mockMvc.perform(put(API_PREFIX + PROFILE + "/folder/subfolder/documentname2?" + OLD_CONFIG_HASH + "=uncorrectHash")
                .content("some content 2")
                .contentType(MediaType.TEXT_PLAIN))
                .andExpect(status().isConflict());
    }

    @Test
    @SneakyThrows
    public void testYmlJson() {
        mockMvc.perform(post(API_PREFIX + PROFILE + "/folder/subfolder/documentname.yml")
                .content("field: \"field value\"")
                .contentType(MediaType.TEXT_PLAIN))
                .andExpect(status().is2xxSuccessful());
        mockMvc.perform(get(API_PREFIX + PROFILE + "/folder/subfolder/documentname.yml?toJson")
                .contentType(MediaType.TEXT_PLAIN))
            .andExpect(status().is2xxSuccessful())
            .andExpect(content().contentType(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$.field").value("field value"));
    }

    @Test
    @SneakyThrows
    public void testDeleteDocument() {
        mockMvc.perform(post(API_PREFIX + PROFILE + "/folder/subfolder/documentname3")
                .content("some content")
                .contentType(MediaType.TEXT_PLAIN))
                .andExpect(status().is2xxSuccessful());
        mockMvc.perform(get(API_PREFIX + PROFILE + "/folder/subfolder/documentname3")
                .contentType(MediaType.TEXT_PLAIN))
                .andExpect(content().string("some content"))
                .andExpect(status().is2xxSuccessful());
        mockMvc.perform(delete(API_PREFIX + PROFILE + "/folder/subfolder/documentname3")
                .contentType(MediaType.TEXT_PLAIN))
                .andExpect(status().is2xxSuccessful());
        mockMvc.perform(get(API_PREFIX + PROFILE + "/folder/subfolder/documentname3")
                .contentType(MediaType.TEXT_PLAIN))
                .andExpect(status().isNotFound());
    }

    @Test
    @SneakyThrows
    public void testWebappPublicConfigExternalization() {
        mockMvc.perform(post(API_PREFIX + PROFILE + "/webapp/settings-public.yml")
                        .content("varForReplace: ${environment.VARIABLE_FOR_REPLACE}")
                        .contentType(MediaType.TEXT_PLAIN))
                .andExpect(status().is2xxSuccessful());
        mockMvc.perform(get(API_PREFIX + PROFILE + "/webapp/settings-public.yml?toJson&processed=true")
                        .contentType(MediaType.TEXT_PLAIN))
                .andExpect(content().string("{\"varForReplace\":\"expectedValue\"}"))
                .andExpect(status().is2xxSuccessful());
    }

    @Test
    @SneakyThrows
    public void testWebappPublicConfigExternalizationFromTenantProfile() {
        mockMvc.perform(post(API_PREFIX + PROFILE + "/tenant-profile.yml")
                        .content("---\nenvironment:\n  VARIABLE_FOR_REPLACE_FROM_TENANT_PROFILE: expectedValue")
                        .contentType(MediaType.TEXT_PLAIN))
                .andExpect(status().is2xxSuccessful());
        mockMvc.perform(post(API_PREFIX + PROFILE + "/webapp/settings-public.yml")
            .content("varForReplaceFromTenantProfile: ${environment.VARIABLE_FOR_REPLACE_FROM_TENANT_PROFILE}")
            .contentType(MediaType.TEXT_PLAIN))
            .andExpect(status().is2xxSuccessful());
        mockMvc.perform(get(API_PREFIX + PROFILE + "/webapp/settings-public.yml?toJson&processed=true")
                        .contentType(MediaType.TEXT_PLAIN))
                .andExpect(content().string("{\"varForReplaceFromTenantProfile\":\"expectedValue\"}"))
                .andExpect(status().is2xxSuccessful());
    }

    @Test
    @SneakyThrows
    public void testWebappPublicConfigExternalizationFromTenantProfileWithCrossReference() {
        mockMvc.perform(post(API_PREFIX + PROFILE + "/tenant-profile.yml")
                .content(
                    // language=YAML
                """
                ---
                environment:
                  VARIABLE_FOR_REPLACE: defaultValue
                  VARIABLE_FOR_REPLACE_FROM_TENANT_PROFILE: ${environment.VARIABLE_FOR_REPLACE}
                """)
                .contentType(MediaType.TEXT_PLAIN))
            .andExpect(status().is2xxSuccessful());
        mockMvc.perform(post(API_PREFIX + PROFILE + "/webapp/settings-public.yml")
                .content("varForReplaceFromTenantProfile: ${environment.VARIABLE_FOR_REPLACE_FROM_TENANT_PROFILE}")
                .contentType(MediaType.TEXT_PLAIN))
            .andExpect(status().is2xxSuccessful());
        mockMvc.perform(get(API_PREFIX + PROFILE + "/webapp/settings-public.yml?toJson&processed=true")
                .contentType(MediaType.TEXT_PLAIN))
            .andExpect(content().string("{\"varForReplaceFromTenantProfile\":\"expectedValue\"}"))
            .andExpect(status().is2xxSuccessful());
    }

    @Test
    @SneakyThrows
    public void testWebappPrivateConfigExternalization() {
        mockMvc.perform(post(API_PREFIX + PROFILE + "/webapp/settings-private.yml")
                        .content("varForReplace: ${environment.VARIABLE_FOR_REPLACE}")
                        .contentType(MediaType.TEXT_PLAIN))
                .andExpect(status().is2xxSuccessful());
        mockMvc.perform(get(API_PREFIX + PROFILE + "/webapp/settings-private.yml?toJson&processed=true")
                        .contentType(MediaType.TEXT_PLAIN))
                .andExpect(content().string("{\"varForReplace\":\"expectedValue\"}"))
                .andExpect(status().is2xxSuccessful());
    }

    @Test
    @SneakyThrows
    public void testPublicWebappConfigExternalization() {
        environmentVariables.set("VARIABLE_FOR_REPLACE", "expectedValue");
        mockMvc.perform(post(API_PREFIX + PROFILE + "/webapp/public/config.yml")
                        .content("varForReplace: ${environment.VARIABLE_FOR_REPLACE}")
                        .contentType(MediaType.TEXT_PLAIN))
                .andExpect(status().is2xxSuccessful());
        mockMvc.perform(get(API_PREFIX + PROFILE + "/webapp/public/config.yml?toJson&processed=true")
                        .contentType(MediaType.TEXT_PLAIN))
                .andExpect(content().string("{\"varForReplace\":\"expectedValue\"}"))
                .andExpect(status().is2xxSuccessful());
    }

    @Test
    @SneakyThrows
    public void testPublicCssFileIsServedAsStylesheet() {
        // dedicated folder so this test does not pollute the exact-size assertions of the listing tests
        String css = ":root { --p-primary-color: #6460a4; }";
        addPublicFile("/webapp/public/css-content-type/theme.css", css);

        mockMvc.perform(get(API_PREFIX + PROFILE + "/webapp/public/css-content-type/theme.css"))
                .andExpect(status().isOk())
                .andExpect(content().contentType("text/css;charset=UTF-8"))
                .andExpect(content().string(css));
    }

    @Test
    @SneakyThrows
    public void testListPublicFilesByFolderRecursively() {
        addPublicFile("/webapp/public/translations/en/common.json", "{\"a\":1}");
        addPublicFile("/webapp/public/translations/en/errors.json", "{\"b\":2}");
        addPublicFile("/webapp/public/translations/en/nested/extra.json", "{\"c\":3}");
        // siblings/outside that must NOT be listed
        addPublicFile("/webapp/public/translations/uk/common.json", "{\"d\":4}");
        addPublicFile("/webapp/settings-public.yml", "k: v");

        mockMvc.perform(get(API_PREFIX + PROFILE + "/webapp/public/translations/en?list"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", Matchers.hasSize(3)))
                .andExpect(jsonPath("$[*].path", Matchers.containsInAnyOrder(
                    "/webapp/public/translations/en/common.json",
                    "/webapp/public/translations/en/errors.json",
                    "/webapp/public/translations/en/nested/extra.json")))
                // content (translations) is returned alongside each path
                .andExpect(jsonPath("$[?(@.path == '/webapp/public/translations/en/common.json')].content",
                    Matchers.contains("{\"a\":1}")))
                .andExpect(jsonPath("$[?(@.path == '/webapp/public/translations/en/errors.json')].content",
                    Matchers.contains("{\"b\":2}")))
                .andExpect(jsonPath("$[?(@.path == '/webapp/public/translations/en/nested/extra.json')].content",
                    Matchers.contains("{\"c\":3}")));
    }

    @Test
    @SneakyThrows
    public void testListReturnsProcessedConfigContent() {
        environmentVariables.set("VARIABLE_FOR_REPLACE", "expectedValue");
        // dedicated folder so this test does not pollute the exact-size assertions of the other listing tests
        // a file that is transformed by a processor (env externalization) -> processed content differs from raw
        addPublicFile("/webapp/public/env-externalized/config.yml",
            "greeting: ${environment.VARIABLE_FOR_REPLACE}");

        mockMvc.perform(get(API_PREFIX + PROFILE + "/webapp/public/env-externalized?list"))
                .andExpect(status().isOk())
                // the listing must expose the processed content, not the raw ${...} placeholder
                .andExpect(jsonPath("$[?(@.path == '/webapp/public/env-externalized/config.yml')].content",
                    Matchers.contains("greeting: expectedValue")));
    }

    @Test
    @SneakyThrows
    public void testListPublicFilesForEmptyFolderReturnsEmptyArray() {
        mockMvc.perform(get(API_PREFIX + PROFILE + "/webapp/public/does/not/exist?list"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", Matchers.hasSize(0)));
    }

    @Test
    @SneakyThrows
    public void testListConfinesTraversalToPublicFolder() {
        addPublicFile("/webapp/public/translations/en/common.json", "{\"a\":1}");
        addPublicFile("/webapp/settings-public.yml", "k: v"); // OUTSIDE the public folder

        // ../ is normalized back into the public folder, so files outside public are never listed
        mockMvc.perform(get(API_PREFIX + PROFILE + "/webapp/public/..?list"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].path", Matchers.everyItem(Matchers.startsWith("/webapp/public/"))))
                .andExpect(jsonPath("$[*].path", Matchers.hasItem("/webapp/public/translations/en/common.json")))
                .andExpect(jsonPath("$[*].path", Matchers.not(Matchers.hasItem("/webapp/settings-public.yml"))));
    }

    @SneakyThrows
    private void addPublicFile(String path, String content) {
        mockMvc.perform(post(API_PREFIX + PROFILE + path)
                        .content(content)
                        .contentType(MediaType.TEXT_PLAIN))
                .andExpect(status().is2xxSuccessful());
    }

    @Test
    @SneakyThrows
    public void testGetConfigurationsByPaths() {
        String firstPath = CONFIG + TENANTS + "/" + TENANT_NAME + "/documentname1";
        String secondPath = CONFIG + TENANTS + "/" + TENANT_NAME + "/documentname2";
        String thirdPath = CONFIG + TENANTS + "/OTHER_" + TENANT_NAME + "/documentname3";
        String relativePath = CONFIG + TENANTS + "/" + TENANT_NAME + "/../OTHER_" + TENANT_NAME + "/documentname3";
        String firstContent = "first content";
        String secondContent = "second content";
        String thirdContent = "third content";

        mockMvc.perform(post(API_PREFIX + firstPath)
                .content(firstContent)
                .contentType(MediaType.TEXT_PLAIN))
            .andExpect(status().is2xxSuccessful());

        mockMvc.perform(post(API_PREFIX + secondPath)
                .content(secondContent)
                .contentType(MediaType.TEXT_PLAIN))
            .andExpect(status().is2xxSuccessful());

        mockMvc.perform(post(API_PREFIX + thirdPath)
                .content(thirdContent)
                .contentType(MediaType.TEXT_PLAIN))
            .andExpect(status().is2xxSuccessful());

        mockMvc.perform(post(API_PREFIX + PROFILE + "/configs_map")
            .content(new ObjectMapper().writeValueAsString(List.of(firstPath, secondPath, thirdPath, relativePath)))
            .contentType(MediaType.APPLICATION_JSON))
            .andDo(print())
            .andExpect(status().is2xxSuccessful())
            .andExpect(content().contentType(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$..path").value(Matchers.containsInAnyOrder(firstPath,secondPath)))
            .andExpect(jsonPath("$..content").value(Matchers.containsInAnyOrder(firstContent,secondContent)));
    }

    @Test
    @SneakyThrows
    public void testGetConfigurationsFromGitByPaths() {
        String firstPath = CONFIG + TENANTS + "/" + TENANT_NAME + "/documentname1";
        String secondPath = CONFIG + TENANTS + "/" + TENANT_NAME + "/documentname2";
        String thirdPath = CONFIG + TENANTS + "/OTHER_" + TENANT_NAME + "/documentname3";
        String relativePath = CONFIG + TENANTS + "/" + TENANT_NAME + "/../OTHER_" + TENANT_NAME + "/documentname3";
        String firstContent = "first content";
        String secondContent = "second content";
        String thirdContent = "third content";
        String updatedInMemory = "updated in memory";

        mockMvc.perform(post(API_PREFIX + firstPath)
                .content(firstContent)
                .contentType(MediaType.TEXT_PLAIN))
            .andExpect(status().is2xxSuccessful());

        mockMvc.perform(post(API_PREFIX + secondPath)
                .content(secondContent)
                .contentType(MediaType.TEXT_PLAIN))
            .andExpect(status().is2xxSuccessful());

        mockMvc.perform(put(API_PREFIX + INMEMORY + secondPath)
                .content(updatedInMemory)
                .contentType(MediaType.TEXT_PLAIN))
            .andExpect(status().is2xxSuccessful());

        mockMvc.perform(post(API_PREFIX + thirdPath)
                .content(thirdContent)
                .contentType(MediaType.TEXT_PLAIN))
            .andExpect(status().is2xxSuccessful());

        mockMvc.perform(post(API_PREFIX + PROFILE + "/configs_map")
                .content(JsonMapper.builder().build().writeValueAsString(List.of(firstPath, secondPath, thirdPath, relativePath)))
                .contentType(MediaType.APPLICATION_JSON))
            .andDo(print())
            .andExpect(status().is2xxSuccessful())
            .andExpect(content().contentType(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$..content").value(Matchers.containsInAnyOrder(firstContent,updatedInMemory)));

        mockMvc.perform(post(API_PREFIX + PROFILE + "/configs_git_map")
                .content(JsonMapper.builder().build().writeValueAsString(List.of(firstPath, secondPath, thirdPath, relativePath)))
                .contentType(MediaType.APPLICATION_JSON))
            .andDo(print())
            .andExpect(status().is2xxSuccessful())
            .andExpect(content().contentType(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$..path").value(Matchers.containsInAnyOrder(firstPath,secondPath)))
            // check that content eq to secondContent, that`s mean it was taken from git (not from in-memory)
            .andExpect(jsonPath("$..content").value(Matchers.containsInAnyOrder(firstContent,secondContent)));
    }

    @Test
    @SneakyThrows
    public void testGetTreeConfigurationsByPaths() {
        Configuration config = new Configuration(TENANT_ALIAS_CONFIG, loadFile("tenantAliasTree.yml"));
        tenantAliasService.updateAliasTree(config);

        String path = CONFIG + TENANTS + "/MAIN/my-config.yml";
        String path2 = CONFIG + TENANTS + "/" + TENANT_NAME + "/my-config.yml";
        String content = "my cool config";
        Configuration mainValue = new Configuration(path, content);

        configurationService.updateConfiguration(mainValue);

        mockMvc.perform(post(API_PREFIX + PROFILE + "/configs_map")
                .param("fetchAll", "false")
                .content(JsonMapper.builder().build().writeValueAsString(List.of(path2)))
                .contentType(MediaType.APPLICATION_JSON))
            .andExpect(status().is2xxSuccessful())
            .andExpect(jsonPath("$..content").value(Matchers.contains(content)));
    }

    @Test
    @SneakyThrows
    public void testGetConfigurationsHashSum() {
        String path = CONFIG + TENANTS + "/" + TENANT_NAME + "/folder/subfolder/documentname";
        String content = "very cool content";

        configurationService.updateConfiguration(new Configuration(path, content));

        mockMvc.perform(get(API_PREFIX + PROFILE + "/configs_hash")
                .contentType(MediaType.APPLICATION_JSON))
            .andExpect(status().is2xxSuccessful())
            .andExpect(content().contentType(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$..hashSum").value(Matchers.notNullValue()));
    }

    @Test
    @SneakyThrows
    public void updateTenantsFromJson() {
        String path = CONFIG + TENANTS + "/" + TENANT_NAME + "/my-config.yml";
        String path2 = CONFIG + TENANTS + "/" + TENANT_NAME + "/my-config2.yml";
        String path3 = CONFIG + TENANTS + "/" + TENANT_NAME + "/../ANOTHER_TENANT/my-config3.yml";
        String path4 = CONFIG + TENANTS + "/" + TENANT_NAME + "/folder/subfolder/subsubfolder/../../my-config4.yml";
        String normalisedPath4 = CONFIG + TENANTS + "/" + TENANT_NAME + "/folder/my-config4.yml";
        String contentToUpdate = "very cool content to update";
        String contentToDelete = "very cool content to delete";
        String updatedContent = "very cool updated content";
        Configuration updatedConfiguration = new Configuration(path, updatedContent);

        configurationService.updateConfiguration(new Configuration(path, contentToUpdate));
        configurationService.updateConfiguration(new Configuration(path2, contentToDelete));

        mockMvc.perform(post(API_PREFIX + PROFILE + "/configs_update")
                .content(JsonMapper.builder().build().writeValueAsString(List.of(
                    updatedConfiguration,
                    new Configuration(path2, ""),
                    new Configuration(path3, "will not be created"),
                    new Configuration(path4, "will be created")
                )))
                .contentType(MediaType.APPLICATION_JSON))
            .andExpect(status().is2xxSuccessful());

        Map<String, Configuration> configurationMap = configurationService.findTenantConfigurations(List.of(), true);
        assertEquals(updatedContent, configurationMap.get(path).getContent());
        assertFalse(configurationMap.containsKey(path2));
        assertFalse(configurationMap.containsKey(path3));
        assertFalse(configurationMap.containsKey(path4));
        assertTrue(configurationMap.containsKey(normalisedPath4));
        assertFalse(configurationMap.containsKey(CONFIG + TENANTS + "/ANOTHER_TENANT/my-config3.yml"));
        assertEquals("will be created", configurationMap.get(normalisedPath4).getContent());
    }

    @Test
    @SneakyThrows
    public void authorizedUserWithPermissionCanGetPrivateWebConfig() {
        mockMvc.perform(post(API_PREFIX + PROFILE + "/webapp/settings-private.yml")
                            .content("some: content")
                            .contentType(MediaType.TEXT_PLAIN))
               .andExpect(status().is2xxSuccessful());
        mockMvc.perform(get(API_PREFIX + PROFILE + "/webapp/settings-private.yml?toJson")
                            .contentType(MediaType.TEXT_PLAIN))
               .andExpect(content().string("{\"some\":\"content\"}"))
               .andExpect(status().is2xxSuccessful());
    }

    @Test
    @SneakyThrows
    public void getDefaultPrivateSettingIfNotExists() {
        mockMvc.perform(delete(API_PREFIX + PROFILE + "/webapp/settings-private.yml"))
               .andExpect(status().is2xxSuccessful());
        mockMvc.perform(get(API_PREFIX + PROFILE + "/webapp/settings-private.yml?toJson")
                            .contentType(MediaType.TEXT_PLAIN))
               .andExpect(status().is2xxSuccessful());
    }

    @Test
    @SneakyThrows
    @WithMockUser(authorities = {"ANONYMOUS"})
    public void notAuthorizedUserCanNotGetPrivateWebConfig() {
        mockMvc.perform(get(API_PREFIX + PROFILE + "/webapp/settings-private.yml?toJson")
                            .contentType(MediaType.TEXT_PLAIN))
               .andExpect(status().isForbidden());
    }

    @Test
    @SneakyThrows
    @WithMockUser(authorities = {"ROLE_USER"})
    public void userWithoutPrivilegeCanNotGetConfigurationsHashSum() {
        mockMvc.perform(get(API_PREFIX + PROFILE + "/configs_hash"))
               .andExpect(status().isForbidden());
        mockMvc.perform(get(API_PREFIX + PROFILE + "/configs_git_hash"))
               .andExpect(status().isForbidden());
    }

}
