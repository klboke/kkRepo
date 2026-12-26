package com.github.klboke.kkrepo.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.argThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;

import com.github.klboke.kkrepo.persistence.jdbc.api.StorageStatisticsDao.BlobStoreUsage;
import com.github.klboke.kkrepo.persistence.jdbc.api.StorageStatisticsDao;
import com.github.klboke.kkrepo.server.statistics.StorageStatisticsService;
import com.github.klboke.kkrepo.persistence.jdbc.api.BlobStoreDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.BlobStoreRecord;
import com.github.klboke.kkrepo.server.support.dao.BlobStoreDaoAdapter;
import com.github.klboke.kkrepo.storage.azure.AzureBlobStoreConfig;
import com.github.klboke.kkrepo.storage.azure.AzureBlobStoreProvider;
import com.github.klboke.kkrepo.storage.azure.admin.AzureBlobStoreAdmin;
import com.github.klboke.kkrepo.storage.azure.admin.AzureContainerSummary;
import com.github.klboke.kkrepo.storage.azure.admin.AzureProbeResult;
import com.github.klboke.kkrepo.storage.azure.config.AzureStorageProperties;
import com.github.klboke.kkrepo.storage.file.FileBlobStorageFactory;
import com.github.klboke.kkrepo.storage.file.FileBlobStorePathValidator;
import com.github.klboke.kkrepo.storage.file.admin.FileBlobStoreAdmin;
import com.github.klboke.kkrepo.storage.file.config.FileStorageProperties;
import com.github.klboke.kkrepo.storage.s3.config.S3StorageProperties;
import com.github.klboke.kkrepo.storage.s3.admin.S3BlobStoreAdmin;
import com.github.klboke.kkrepo.storage.s3.admin.S3BucketSummary;
import com.github.klboke.kkrepo.storage.s3.admin.S3ProbeResult;
import org.springframework.test.web.servlet.ResultMatcher;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class BlobStoresControllerTest {
  @TempDir
  Path tempDir;

  @Test
  void nexusFileLifecycleUsesNamesKeepsQuotaOnInternalEditAndHonorsDeleteGuards() throws Exception {
    var dao = new InMemoryBlobStoreDao();
    var files = new FileStorageProperties();
    files.setBaseDir(tempDir.toString());
    var factory = new FileBlobStorageFactory(files);
    var validator = new FileBlobStorePathValidator();
    var controller = new BlobStoresController(dao, null, new FileBlobStoreAdmin(validator, factory),
        factory, validator, new S3StorageProperties(), null, new MockEnvironment());
    var deletion = mock(BlobStoreDeletionService.class);
    controller.setBlobStoreDeletionService(deletion);
    var stats = mock(StorageStatisticsDao.class);
    controller.setStorageStatistics(new StorageStatisticsService(stats));
    var mvc = MockMvcBuilders.standaloneSetup(controller).build();
    String path = "/service/rest/v1/blobstores";
    String body = """
        {"name":"data","path":"artifacts","softQuota":{"type":"spaceUsedQuota","limit":5000000000}}
        """;
    mvc.perform(post(path + "/file").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isNoContent());
    mvc.perform(post(path + "/file").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isBadRequest());
    var record = dao.findByName("data").orElseThrow();
    org.mockito.Mockito.when(stats.blobStoreUsage()).thenReturn(
        Map.of(record.id(), new BlobStoreUsage(1, 6000000000L, 0, 0)));
    assertEquals("artifacts", controller.nexusStore("file", "data").get("path"));
    assertEquals(true, controller.quotaStatus("data").get("isViolation"));
    assertEquals("File", controller.nexusStores().getFirst().get("type"));
    assertEquals(BigInteger.ONE, controller.nexusStores().getFirst().get("blobCount"));
    controller.update(record.id(), fileRequest("data", "artifacts"));
    assertEquals(Map.of("type", "spaceUsedQuota", "limit", 5000000000L),
        controller.nexusStore("file", "data").get("softQuota"));
    assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
        () -> controller.nexusStore("s3", "data")).getStatusCode());
    assertEquals(HttpStatus.NOT_IMPLEMENTED, assertThrows(ResponseStatusException.class,
        () -> controller.nexusStore("google", "data")).getStatusCode());
    assertThrows(ResponseStatusException.class,
        () -> controller.updateNexusStore("file", "data", Map.of("name", "different", "path", "artifacts")));
    for (var quota : List.of(Map.of("type", "unknown", "limit", 10), Map.of("type", "spaceUsedQuota", "limit", -1))) {
      assertThrows(ResponseStatusException.class, () -> controller.updateNexusStore(
          "file", "data", Map.of("path", "artifacts", "softQuota", quota)));
    }
    controller.updateNexusStore("file", "data", Map.of("path", "artifacts",
        "softQuota", Map.of("type", "spaceRemainingQuota", "limit", 1)));
    assertEquals(false, controller.quotaStatus("data").get("isViolation"));
    controller.updateNexusStore("file", "data", Map.of("path", "artifacts"));
    assertTrue(controller.quotaStatus("data").get("message").toString().contains("no quota"));
    org.mockito.Mockito.doThrow(new ResponseStatusException(HttpStatus.CONFLICT, "in use"))
        .doNothing().when(deletion).deleteEmpty(record.id());
    mvc.perform(delete(path + "/data")).andExpect(status().isBadRequest());
    mvc.perform(delete(path + "/data")).andExpect(status().isNoContent());
    mvc.perform(delete(path + "/missing")).andExpect(status().isNotFound());
  }

  @Test
  void nexusS3SettingsAreNameBasedAndDoNotProbeOrExposeCredentials() {
    var dao = new InMemoryBlobStoreDao();
    var admin = mock(S3BlobStoreAdmin.class);
    var controller = s3Controller(dao, new S3StorageProperties(), admin);
    var bucket = Map.of("name", "artifacts", "region", "eu-west-1", "prefix", "packages");
    var advanced = Map.of("endpoint", "https://s3.example.org", "forcePathStyle", true);
    var config = new LinkedHashMap<String, Object>();
    config.put("bucket", bucket);
    config.put("advancedConnection", advanced);
    config.put("security", Map.of("accessKeyId", "access-id", "secretAccessKey", "test-key"));
    assertEquals(HttpStatus.CREATED, controller.createNexusStore("s3",
        Map.of("name", "store", "bucketConfiguration", config)).getStatusCode());
    var result = controller.nexusStore("s3", "store");
    assertEquals("S3", result.get("type"));
    assertEquals(Map.of("bucket", bucket, "advancedConnection", advanced), result.get("bucketConfiguration"));
    assertFalse(result.toString().contains("test-key"));
    controller.updateNexusStore("s3", "store", result);
    assertEquals("test-key", dao.findByName("store").orElseThrow().attributes().get("secretKey"));
    config.put("security", Map.of("accessKeyId", "access-id", "secretAccessKey", "****"));
    controller.updateNexusStore("s3", "store", Map.of("bucketConfiguration", config));
    assertEquals("test-key", dao.findByName("store").orElseThrow().attributes().get("secretKey"));
    config.put("security", Map.of("role", "unknown"));
    assertThrows(ResponseStatusException.class, () -> controller.updateNexusStore("s3", "store",
        Map.of("bucketConfiguration", config)));
    assertThrows(ResponseStatusException.class, () -> controller.createNexusStore("group", Map.of("name", "x")));
    org.mockito.Mockito.verifyNoInteractions(admin);
  }

  @Test
  void nexusAzureAuthenticationUsesTheExistingCredentialModes() {
    var dao = new InMemoryBlobStoreDao();
    var controller = azureController(dao);
    var config = new LinkedHashMap<String, Object>();
    config.put("accountName", "testaccount");
    config.put("containerName", "testcontainer");
    config.put("authentication", Map.of("authenticationMethod", "ACCOUNTKEY", "accountKey", "private-key"));
    assertEquals(HttpStatus.CREATED, controller.createNexusStore("azure", Map.of(
        "name", "cloud", "bucketConfiguration", config)).getStatusCode());
    assertFalse(controller.nexusStore("azure", "cloud").toString().contains("private-key"));
    for (String mode : List.of("MANAGEDIDENTITY", "ENVIRONMENTVARIABLE")) {
      config.put("authentication", Map.of("method", mode));
      controller.updateNexusStore("azure", "cloud", Map.of("bucketConfiguration", config));
      assertTrue(controller.nexusStore("azure", "cloud").toString().contains(mode));
    }
    config.put("authentication", Map.of("method", "unsupported"));
    assertThrows(ResponseStatusException.class,
        () -> controller.updateNexusStore("azure", "cloud", Map.of("bucketConfiguration", config)));
  }

  @Test
  void deleteEndpointReturnsNoContentOrAUsefulConflict() throws Exception {
    BlobStoresController controller = new BlobStoresController(new EmptyBlobStoreDao(),
        null, null, null, null, new S3StorageProperties(), null, null);
    BlobStoreDeletionService service = mock(BlobStoreDeletionService.class);
    controller.setBlobStoreDeletionService(service);
    var mvc = MockMvcBuilders.standaloneSetup(controller).build();

    mvc.perform(delete("/internal/blob-stores/7"))
        .andExpect(status().isNoContent());
    verify(service).deleteEmpty(7);

    org.mockito.Mockito.doThrow(new ResponseStatusException(HttpStatus.CONFLICT,
        "Blob store is still used by a repository")).when(service).deleteEmpty(8);
    mvc.perform(delete("/internal/blob-stores/8"))
        .andExpect(status().isConflict())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
        .andExpect(jsonField("message", "Blob store is still used by a repository"));
  }

  @Test
  void usageEndpointUsesCatalogWithoutProbingObjectStorage() throws Exception {
    InMemoryBlobStoreDao dao = new InMemoryBlobStoreDao();
    long id = dao.insert(fileRecord("inventory", "inventory"));
    long emptyId = dao.insert(fileRecord("empty", "empty"));
    var statisticsDao = mock(StorageStatisticsDao.class);
    org.mockito.Mockito.when(statisticsDao.blobStoreUsage()).thenReturn(Map.of(id,
        new BlobStoreUsage(new BigInteger("9007199254740993"), new BigInteger("18446744073709551614"),
            new BigInteger("9007199254740992"), new BigInteger("18446744073709551613"))));
    S3BlobStoreAdmin s3 = mock(S3BlobStoreAdmin.class);
    FileBlobStoreAdmin file = mock(FileBlobStoreAdmin.class);
    BlobStoresController controller = new BlobStoresController(dao, s3, file, null, null,
        new S3StorageProperties(), null, null);
    controller.setStorageStatistics(new StorageStatisticsService(statisticsDao));
    var mvc = MockMvcBuilders.standaloneSetup(controller).build();
    var result = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
        "/internal/blob-stores/statistics/usage")).andExpect(status().isOk()).andReturn();
    var json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(result.getResponse().getContentAsString());
    var usage = json.path("usage").path(Long.toString(id));
    Map.of("blobCount", "9007199254740993", "totalBytes", "18446744073709551614",
        "pendingDeletionCount", "9007199254740992", "pendingDeletionBytes", "18446744073709551613")
        .forEach((key, expected) -> {
          assertTrue(usage.path(key).isTextual(), key);
          assertEquals(expected, usage.path(key).textValue(), key);
          assertEquals("0", json.path("usage").path(Long.toString(emptyId)).path(key).textValue());
        });
    assertEquals(30, json.path("maxAgeSeconds").asLong());
    org.mockito.Mockito.verifyNoInteractions(s3, file);
  }

  @Test
  void emptyDatabaseDoesNotExposeRuntimeConfiguredBlobStore() {
    BlobStoresController controller = new BlobStoresController(
        new EmptyBlobStoreDao(),
        null,
        null,
        null,
        null,
        new S3StorageProperties(),
        null,
        null);

    BlobStoresController.BlobStoresResponse response = controller.list();

    assertTrue(response.stores().isEmpty());
  }

  @Test
  void createsAndChecksFileBlobStore() {
    InMemoryBlobStoreDao dao = new InMemoryBlobStoreDao();
    FileStorageProperties fileProperties = new FileStorageProperties();
    fileProperties.setBaseDir(tempDir.toString());
    FileBlobStorageFactory fileFactory = new FileBlobStorageFactory(fileProperties);
    FileBlobStorePathValidator pathValidator = new FileBlobStorePathValidator();
    BlobStoresController controller = new BlobStoresController(
        dao,
        null,
        new FileBlobStoreAdmin(pathValidator, fileFactory),
        fileFactory,
        pathValidator,
        new S3StorageProperties(),
        null,
        new MockEnvironment());

    BlobStoresController.BlobStoreView created = controller.create(new BlobStoresController.BlobStoreRequest(
        "disk",
        "file",
        "file",
        null,
        null,
        null,
        null,
        "hosted",
        null,
        null,
        null));

    assertEquals("file", created.type());
    assertEquals("file", created.engine());
    assertEquals(0, created.objectCount());
    assertEquals(0, created.totalSize());
    assertTrue(Files.isDirectory(tempDir.resolve("hosted")));

    BlobStoresController.BlobStoreProbeResult result = controller.check(created.id());

    assertTrue(result.ok());
    assertTrue(result.summary().bucketExists());
    assertEquals(0, result.summary().objectCount());
    assertEquals(0, result.summary().totalSize());
  }

  @Test
  void listsBlobStoresWithoutAssetUsageAggregation() {
    InMemoryBlobStoreDao dao = new InMemoryBlobStoreDao();
    dao.insert(fileRecord("disk-a", "hosted-a"));
    dao.insert(fileRecord("disk-b", "hosted-b"));
    FileStorageProperties fileProperties = new FileStorageProperties();
    fileProperties.setBaseDir(tempDir.toString());
    FileBlobStorageFactory fileFactory = new FileBlobStorageFactory(fileProperties);
    FileBlobStorePathValidator pathValidator = new FileBlobStorePathValidator();
    BlobStoresController controller = new BlobStoresController(
        dao,
        null,
        new FileBlobStoreAdmin(pathValidator, fileFactory),
        fileFactory,
        pathValidator,
        new S3StorageProperties(),
        null,
        new MockEnvironment());

    BlobStoresController.BlobStoresResponse response = controller.list();

    assertEquals(2, response.stores().size());
    assertEquals(0, response.stores().get(0).objectCount());
    assertEquals(0, response.stores().get(0).totalSize());
    assertEquals(0, response.stores().get(1).objectCount());
    assertEquals(0, response.stores().get(1).totalSize());
  }

  @Test
  void s3BlobStoreCreatePersistsMultipartTuningAttributes() {
    InMemoryBlobStoreDao dao = new InMemoryBlobStoreDao();
    BlobStoresController controller = new BlobStoresController(
        dao,
        null,
        null,
        null,
        null,
        new S3StorageProperties(),
        null,
        new MockEnvironment());

    BlobStoresController.BlobStoreView created = controller.create(new BlobStoresController.BlobStoreRequest(
        "s3",
        "s3",
        "oss-native",
        "http://oss.local",
        "cn-hangzhou",
        "bucket",
        "repo",
        null,
        "ak",
        "sk",
        true,
        32L * 1024 * 1024,
        8L * 1024 * 1024,
        6));

    BlobStoreRecord stored = dao.findById(created.id()).orElseThrow();
    assertEquals(32L * 1024 * 1024, stored.attributes().get("multipartThresholdBytes"));
    assertEquals(8L * 1024 * 1024, stored.attributes().get("multipartPartSizeBytes"));
    assertEquals(6, stored.attributes().get("multipartConcurrency"));
    assertEquals(6, created.multipartConcurrency());
  }

  @Test
  void rejectsEveryBackendChangeBeforeValidatingSettingsEvenOnEmptyStores() throws Exception {
    var dao = new InMemoryBlobStoreDao();
    var mvc = MockMvcBuilders.standaloneSetup(azureController(dao)).build();
    var engines = Map.of("file", "file", "azure", "azure", "aws-s3", "s3", "oss-native", "s3");
    for (var from : engines.entrySet()) {
      long id = dao.insert(new BlobStoreRecord(null, from.getKey(), from.getValue(), null, null,
          null, "", Map.of("engine", from.getKey())));
      var original = dao.findById(id).orElseThrow();
      for (var to : engines.entrySet()) {
        if (from.equals(to)) continue;
        mvc.perform(put("/internal/blob-stores/" + id).contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"type":"%s","engine":"%s"}
                """.formatted(to.getValue(), to.getKey())))
            .andExpect(status().isConflict())
            .andExpect(jsonField("message",
                "Blob store type and engine cannot be changed after creation. Create a new blob store instead."));
        assertEquals(original, dao.findById(id).orElseThrow());
      }
    }
  }

  @Test
  void validatesBothSelectorsAndKeepsTheStoredEngineForSettingsOnlyEdits() throws Exception {
    var dao = new InMemoryBlobStoreDao();
    var admin = mock(S3BlobStoreAdmin.class);
    var controller = s3Controller(dao, new S3StorageProperties(), admin);
    var mvc = MockMvcBuilders.standaloneSetup(controller).build();
    long id = dao.insert(new BlobStoreRecord(null, "oss", "s3", "https://oss.example.org", "cn-hangzhou",
        "bucket", "", Map.of("engine", "oss", "accessKey", "ak", "secretKey", "sk")));
    String path = "/internal/blob-stores/" + id;
    for (String change : List.of(
        "{\"type\":\"file\"}",
        "{\"engine\":\"aws-s3\"}",
        "{\"type\":\"s3\",\"engine\":\"azure\"}",
        "{\"type\":\"azure\",\"engine\":\"oss-native\"}")) {
      mvc.perform(put(path).contentType(MediaType.APPLICATION_JSON).content(change))
          .andExpect(status().isConflict());
    }
    mvc.perform(put("/service/rest/v1/blobstores/file/oss").contentType(MediaType.APPLICATION_JSON)
        .content("{\"path\":\"other\"}")).andExpect(status().isNotFound());
    long awsId = dao.insert(new BlobStoreRecord(null, "aws", "s3", null, null, null, "",
        Map.of("engine", "aws-s3")));
    mvc.perform(put("/internal/blob-stores/" + awsId).contentType(MediaType.APPLICATION_JSON)
        .content("{\"engine\":\"unknown\"}")).andExpect(status().isConflict());
    org.mockito.Mockito.verifyNoInteractions(admin);
    for (String selector : List.of("", "\"engine\":\"oss-native\",")) {
      mvc.perform(put(path).contentType(MediaType.APPLICATION_JSON).content("""
          {%s"endpoint":"https://oss.example.org","region":"cn-hangzhou","bucket":"bucket","prefix":"updated"}
          """.formatted(selector))).andExpect(status().isOk()).andExpect(jsonField("engine", "oss-native"));
      var saved = dao.findById(id).orElseThrow();
      assertEquals("oss", saved.storedEngine());
      assertEquals("sk", saved.attributes().get("secretKey"));
      assertEquals("updated", saved.prefix());
    }
  }

  @Test
  void awsCreateAcceptsAbsentEmptyAndBlankCredentialsAndRejectsPartialPairs() throws Exception {
    InMemoryBlobStoreDao dao = new InMemoryBlobStoreDao();
    var mvc = MockMvcBuilders.standaloneSetup(s3Controller(dao, new S3StorageProperties(), null)).build();
    for (String keys : List.of("", ", \"accessKey\":\"\", \"secretKey\":\" \"")) {
      String name = "aws-" + dao.list().size();
      mvc.perform(post("/internal/blob-stores").contentType(MediaType.APPLICATION_JSON)
          .content(s3Request(name, "aws-s3", keys)))
          .andExpect(status().isOk()).andExpect(jsonField("credentialSource", "default"));
      BlobStoreRecord saved = dao.findByName(name).orElseThrow();
      assertEquals("", saved.attributes().get("accessKey"));
      assertEquals("", saved.attributes().get("secretKey"));
    }
    for (String keys : List.of(
        ", \"accessKey\":\"ak\"", ", \"secretKey\":\"sk\"",
        ", \"credentialSource\":\"static\"", ", \"credentialSource\":\"unknown\"")) {
      mvc.perform(post("/internal/blob-stores").contentType(MediaType.APPLICATION_JSON)
          .content(s3Request("invalid", "aws-s3", keys))).andExpect(status().isBadRequest());
    }
    mvc.perform(post("/internal/blob-stores").contentType(MediaType.APPLICATION_JSON)
        .content(s3Request("oss", "oss-native", ""))).andExpect(status().isBadRequest());
    mvc.perform(post("/internal/blob-stores").contentType(MediaType.APPLICATION_JSON)
        .content(s3Request("oss", "oss-native", ", \"credentialSource\":\"default\"")))
        .andExpect(status().isBadRequest());
    assertEquals(2, dao.list().size());
  }

  @Test
  void ossRolesRequireAnExplicitOssSourceAndRejectKeyMaterial() throws Exception {
    var dao = new InMemoryBlobStoreDao();
    var mvc = MockMvcBuilders.standaloneSetup(s3Controller(dao, new S3StorageProperties(), null)).build();
    for (String role : List.of("ecs-ram-role", "oidc-role-arn")) {
      String source = ", \"credentialSource\":\"" + role + "\"";
      mvc.perform(post("/internal/blob-stores").contentType(MediaType.APPLICATION_JSON)
          .content(s3Request("bad", "aws-s3", source))).andExpect(status().isBadRequest());
      mvc.perform(post("/internal/blob-stores").contentType(MediaType.APPLICATION_JSON)
          .content(s3Request("bad", "oss-native", source + ", \"accessKey\":\"ak\", \"secretKey\":\"sk\"")))
          .andExpect(status().isBadRequest());
      mvc.perform(post("/internal/blob-stores").contentType(MediaType.APPLICATION_JSON)
          .content(s3Request(role, "oss-native", source)))
          .andExpect(status().isOk()).andExpect(jsonField("credentialSource", role))
          .andExpect(jsonField("accessKeyConfigured", false)).andExpect(jsonField("secretConfigured", false));
      assertEquals(role, dao.findByName(role).orElseThrow().attributes().get("credentialSource"));
    }
    assertEquals(2, dao.list().size());
  }

  @Test
  void ossRoleEditsClearKeysSurviveSettingsUpdatesAndReachTheProbe() throws Exception {
    var dao = new InMemoryBlobStoreDao();
    var defaults = new S3StorageProperties();
    defaults.setAccessKey("global-ak");
    defaults.setSecretKey("global-sk");
    var admin = mock(S3BlobStoreAdmin.class);
    var summary = new S3BucketSummary("oss", "", "cn-hangzhou", "bucket", "Started", true, 0, 0, "");
    org.mockito.Mockito.when(admin.summary(org.mockito.ArgumentMatchers.any())).thenReturn(summary);
    org.mockito.Mockito.when(admin.probeReadWrite(org.mockito.ArgumentMatchers.any()))
        .thenReturn(new S3ProbeResult(true, "dev/probe", "OK", summary));
    var mvc = MockMvcBuilders.standaloneSetup(s3Controller(dao, defaults, admin)).build();
    mvc.perform(post("/internal/blob-stores").contentType(MediaType.APPLICATION_JSON)
        .content(s3Request("oss", "oss-native", ", \"accessKey\":\"ak\", \"secretKey\":\"sk\"")))
        .andExpect(status().isOk()).andExpect(jsonField("credentialSource", "static"));
    long id = dao.findByName("oss").orElseThrow().id();
    for (String role : List.of("ecs-ram-role", "oidc-role-arn")) {
      mvc.perform(put("/internal/blob-stores/" + id).contentType(MediaType.APPLICATION_JSON)
          .content(s3Request("oss", "oss-native", ", \"credentialSource\":\"" + role + "\"")))
          .andExpect(status().isOk()).andExpect(jsonField("credentialSource", role));
      mvc.perform(put("/internal/blob-stores/" + id).contentType(MediaType.APPLICATION_JSON)
          .content(s3Request("oss", "oss-native", ", \"prefix\":\"team\", \"secretKey\":\"\"")))
          .andExpect(status().isOk()).andExpect(jsonField("credentialSource", role))
          .andExpect(jsonField("secretConfigured", false));
      var attributes = dao.findById(id).orElseThrow().attributes();
      assertEquals("", attributes.get("accessKey"));
      assertEquals("", attributes.get("secretKey"));
      mvc.perform(post("/internal/blob-stores/" + id + "/check"))
          .andExpect(status().isOk()).andExpect(jsonField("ok", true));
      verify(admin).probeReadWrite(argThat(config -> config.credentialSource().id().equals(role)
          && config.accessKey().isEmpty() && config.secretKey().isEmpty()));
    }
    mvc.perform(put("/internal/blob-stores/" + id).contentType(MediaType.APPLICATION_JSON)
        .content(s3Request("oss", "oss-native", ", \"credentialSource\":\"static\"")))
        .andExpect(status().isBadRequest());
    mvc.perform(put("/internal/blob-stores/" + id).contentType(MediaType.APPLICATION_JSON)
        .content(s3Request("oss", "oss-native",
            ", \"credentialSource\":\"static\", \"accessKey\":\"new-ak\", \"secretKey\":\"new-sk\"")))
        .andExpect(status().isOk()).andExpect(jsonField("credentialSource", "static"));
    assertEquals("new-sk", dao.findById(id).orElseThrow().attributes().get("secretKey"));
  }

  @Test
  void updateKeepsStaticSecretsUnlessDefaultChainIsExplicitlySelected() throws Exception {
    InMemoryBlobStoreDao dao = new InMemoryBlobStoreDao();
    S3StorageProperties defaults = new S3StorageProperties();
    defaults.setAccessKey("global-ak");
    defaults.setSecretKey("global-sk");
    var admin = mock(S3BlobStoreAdmin.class);
    var controller = s3Controller(dao, defaults, admin);
    var mvc = MockMvcBuilders.standaloneSetup(controller).build();
    mvc.perform(post("/internal/blob-stores").contentType(MediaType.APPLICATION_JSON)
        .content(s3Request("aws", "aws-s3", ", \"accessKey\":\"ak\", \"secretKey\":\"sk\"")))
        .andExpect(status().isOk()).andExpect(jsonField("credentialSource", "static"));
    long id = dao.findByName("aws").orElseThrow().id();
    mvc.perform(put("/internal/blob-stores/" + id).contentType(MediaType.APPLICATION_JSON)
        .content(s3Request("aws", "aws-s3", ", \"accessKey\":\"\", \"secretKey\":\"\"")))
        .andExpect(status().isOk()).andExpect(jsonField("secretConfigured", true));
    assertEquals("sk", dao.findById(id).orElseThrow().attributes().get("secretKey"));
    mvc.perform(put("/internal/blob-stores/" + id).contentType(MediaType.APPLICATION_JSON)
        .content(s3Request("aws", "aws-s3", ", \"credentialSource\":\"default\"")))
        .andExpect(status().isOk()).andExpect(jsonField("credentialSource", "default"))
        .andExpect(jsonField("accessKeyConfigured", false))
        .andExpect(jsonField("secretConfigured", false));
    assertEquals("", dao.findById(id).orElseThrow().attributes().get("accessKey"));
    assertEquals("", dao.findById(id).orElseThrow().attributes().get("secretKey"));
    // Both management summaries and subsequent edits must retain the empty state despite globals.
    mvc.perform(put("/internal/blob-stores/" + id).contentType(MediaType.APPLICATION_JSON)
        .content(s3Request("aws", "aws-s3", ""))).andExpect(status().isOk());
    verify(admin, atLeastOnce()).summary(argThat(config -> config.usesDefaultCredentials()));
    assertEquals("", dao.findById(id).orElseThrow().attributes().get("secretKey"));
    mvc.perform(put("/internal/blob-stores/" + id).contentType(MediaType.APPLICATION_JSON)
        .content(s3Request("aws", "aws-s3", ", \"credentialSource\":\"static\"")))
        .andExpect(status().isBadRequest());
    mvc.perform(put("/internal/blob-stores/" + id).contentType(MediaType.APPLICATION_JSON)
        .content(s3Request("aws", "aws-s3", ", \"credentialSource\":\"static\", \"accessKey\":\"new-ak\", \"secretKey\":\"new-sk\"")))
        .andExpect(status().isOk()).andExpect(jsonField("credentialSource", "static"));
    assertEquals("new-sk", dao.findById(id).orElseThrow().attributes().get("secretKey"));
  }

  @Test
  void azureEditKeepsAStoredSecretWhenTheFieldIsLeftBlank() throws Exception {
    InMemoryBlobStoreDao dao = new InMemoryBlobStoreDao();
    var mvc = MockMvcBuilders.standaloneSetup(azureController(dao)).build();
    mvc.perform(post("/internal/blob-stores").contentType(MediaType.APPLICATION_JSON)
        .content(azureRequest("azure", ", \"credentialType\":\"account-key\", \"accountKey\":\"key-1\"")))
        .andExpect(status().isOk())
        .andExpect(jsonField("credentialSource", "account-key"))
        .andExpect(jsonField("accountKeyConfigured", true));
    long id = dao.findByName("azure").orElseThrow().id();

    // The admin console sends an empty string when the operator does not retype the key.
    mvc.perform(put("/internal/blob-stores/" + id).contentType(MediaType.APPLICATION_JSON)
        .content(azureRequest("azure", ", \"credentialType\":\"account-key\", \"accountKey\":\"\", \"prefix\":\"team\"")))
        .andExpect(status().isOk()).andExpect(jsonField("accountKeyConfigured", true));
    BlobStoreRecord kept = dao.findById(id).orElseThrow();
    assertEquals("key-1", kept.attributes().get("accountKey"));
    assertEquals("team", kept.prefix());

    mvc.perform(put("/internal/blob-stores/" + id).contentType(MediaType.APPLICATION_JSON)
        .content(azureRequest("azure", ", \"accountKey\":\"key-2\"")))
        .andExpect(status().isOk());
    assertEquals("key-2", dao.findById(id).orElseThrow().attributes().get("accountKey"));
  }

  @Test
  void azureSwitchingToAPlatformIdentityClearsSecretsAndUnusedSettings() throws Exception {
    InMemoryBlobStoreDao dao = new InMemoryBlobStoreDao();
    var mvc = MockMvcBuilders.standaloneSetup(azureController(dao)).build();
    mvc.perform(post("/internal/blob-stores").contentType(MediaType.APPLICATION_JSON)
        .content(azureRequest("azure", ", \"credentialType\":\"sas\", \"sasToken\":\"sv=1&sig=x\"")))
        .andExpect(status().isOk()).andExpect(jsonField("sasTokenConfigured", true));
    long id = dao.findByName("azure").orElseThrow().id();

    mvc.perform(put("/internal/blob-stores/" + id).contentType(MediaType.APPLICATION_JSON)
        .content(azureRequest("azure", ", \"credentialType\":\"default\", \"tenantId\":\"tenant\","
            + " \"tokenFilePath\":\"/var/run/token\"")))
        .andExpect(status().isOk())
        .andExpect(jsonField("credentialSource", "default"))
        .andExpect(jsonField("sasTokenConfigured", false));
    Map<String, Object> attributes = dao.findById(id).orElseThrow().attributes();
    assertEquals("", attributes.get("sasToken"));
    assertEquals("tenant", attributes.get("tenantId"));
    // DefaultAzureCredential cannot use a per-store token file, so none is kept.
    assertEquals("", attributes.get("tokenFilePath"));

    mvc.perform(put("/internal/blob-stores/" + id).contentType(MediaType.APPLICATION_JSON)
        .content(azureRequest("azure", ", \"credentialType\":\"workload-identity\","
            + " \"tokenFilePath\":\"/var/run/token\"")))
        .andExpect(status().isOk());
    assertEquals("/var/run/token", dao.findById(id).orElseThrow().attributes().get("tokenFilePath"));
  }

  @Test
  void azureRejectsUnknownCredentialTypesAndMissingSecrets() throws Exception {
    InMemoryBlobStoreDao dao = new InMemoryBlobStoreDao();
    var mvc = MockMvcBuilders.standaloneSetup(azureController(dao)).build();

    mvc.perform(post("/internal/blob-stores").contentType(MediaType.APPLICATION_JSON)
        .content(azureRequest("typo", ", \"credentialType\":\"acount-key\", \"accountKey\":\"key\"")))
        .andExpect(status().isBadRequest());
    mvc.perform(post("/internal/blob-stores").contentType(MediaType.APPLICATION_JSON)
        .content(azureRequest("no-key", ", \"credentialType\":\"account-key\"")))
        .andExpect(status().isBadRequest());
    mvc.perform(post("/internal/blob-stores").contentType(MediaType.APPLICATION_JSON)
        .content(azureRequest("secret-with-identity", ", \"credentialType\":\"workload-identity\"")
            .replace("}", ", \"accountKey\":\"key\"}")))
        .andExpect(status().isOk());
    assertEquals("", dao.findByName("secret-with-identity").orElseThrow().attributes().get("accountKey"));
    assertEquals(1, dao.list().size());
  }

  @Test
  void azureEditClearsAnExplicitlyEmptyEndpointAndPrefixButKeepsOmittedOnes() throws Exception {
    InMemoryBlobStoreDao dao = new InMemoryBlobStoreDao();
    var mvc = MockMvcBuilders.standaloneSetup(azureController(dao)).build();
    mvc.perform(post("/internal/blob-stores").contentType(MediaType.APPLICATION_JSON)
        .content(azureRequest("azure", ", \"endpoint\":\"https://myaccount.z01.blob.storage.azure.net\","
            + " \"prefix\":\"old-prefix\"")))
        .andExpect(status().isOk());
    long id = dao.findByName("azure").orElseThrow().id();

    // Omitted settings keep their stored values.
    mvc.perform(put("/internal/blob-stores/" + id).contentType(MediaType.APPLICATION_JSON)
        .content(azureRequest("azure", "")))
        .andExpect(status().isOk());
    BlobStoreRecord kept = dao.findById(id).orElseThrow();
    assertEquals("https://myaccount.z01.blob.storage.azure.net", kept.endpoint());
    assertEquals("old-prefix", kept.prefix());

    // Explicit blanks clear them: the endpoint is derived from the account again.
    mvc.perform(put("/internal/blob-stores/" + id).contentType(MediaType.APPLICATION_JSON)
        .content(azureRequest("azure", ", \"endpoint\":\"\", \"prefix\":\"\"")))
        .andExpect(status().isOk());
    BlobStoreRecord cleared = dao.findById(id).orElseThrow();
    assertTrue(cleared.endpoint() == null || cleared.endpoint().isEmpty(), cleared.endpoint());
    assertEquals("", cleared.prefix());

    // An edit that names neither type nor engine stays on the store's existing backend.
    mvc.perform(put("/internal/blob-stores/" + id).contentType(MediaType.APPLICATION_JSON)
        .content("{\"name\":\"azure\",\"prefix\":\"new-prefix\"}"))
        .andExpect(status().isOk());
    BlobStoreRecord retyped = dao.findById(id).orElseThrow();
    assertEquals("azure", retyped.type());
    assertEquals("new-prefix", retyped.prefix());
    assertEquals("myaccount", retyped.attributes().get("accountName"));
  }

  @Test
  void azureCreateInheritsTheNodeCredentialDefaults() throws Exception {
    AzureStorageProperties defaults = new AzureStorageProperties();
    defaults.setEndpoint("http://127.0.0.1:10000/devstoreaccount1");
    defaults.setCredentialType("account-key");
    defaults.setAccountKey("node-key");
    InMemoryBlobStoreDao dao = new InMemoryBlobStoreDao();
    var mvc = MockMvcBuilders.standaloneSetup(azureController(dao, defaults)).build();

    // No credential settings at all: the node's account-key mode and key apply.
    mvc.perform(post("/internal/blob-stores").contentType(MediaType.APPLICATION_JSON)
        .content(azureRequest("inherits-all", "")))
        .andExpect(status().isOk())
        .andExpect(jsonField("credentialSource", "account-key"))
        .andExpect(jsonField("accountKeyConfigured", true));
    Map<String, Object> attributes = dao.findByName("inherits-all").orElseThrow().attributes();
    assertEquals("account-key", attributes.get("credentialType"));
    assertFalse(attributes.containsKey("accountKey"), "the node key must not be copied into the row");

    // An explicit mode with the key omitted still uses the node key.
    mvc.perform(post("/internal/blob-stores").contentType(MediaType.APPLICATION_JSON)
        .content(azureRequest("inherits-key", ", \"credentialType\":\"account-key\"")))
        .andExpect(status().isOk())
        .andExpect(jsonField("accountKeyConfigured", true));

    // A token mode never inherits the node key, and the node endpoint is plain HTTP, so it is refused.
    mvc.perform(post("/internal/blob-stores").contentType(MediaType.APPLICATION_JSON)
        .content(azureRequest("token", ", \"credentialType\":\"default\"")))
        .andExpect(status().isBadRequest());
  }

  @Test
  void azureCheckRunsTheAzureReadWriteProbe() throws Exception {
    InMemoryBlobStoreDao dao = new InMemoryBlobStoreDao();
    AzureBlobStoreAdmin admin = azureAdmin();
    org.mockito.Mockito.when(admin.probeReadWrite(org.mockito.ArgumentMatchers.any())).thenAnswer(invocation -> {
      AzureBlobStoreConfig config = invocation.getArgument(0);
      return new AzureProbeResult(true, "dev/probe.txt", "Read/write probe succeeded",
          new AzureContainerSummary(config.name(), "", config.accountName(), config.container(),
              "Started", true, 1, 5, ""));
    });
    var mvc = MockMvcBuilders.standaloneSetup(azureController(dao, new AzureStorageProperties(), admin)).build();
    mvc.perform(post("/internal/blob-stores").contentType(MediaType.APPLICATION_JSON)
        .content(azureRequest("azure", "")))
        .andExpect(status().isOk());
    long id = dao.findByName("azure").orElseThrow().id();

    mvc.perform(post("/internal/blob-stores/" + id + "/check"))
        .andExpect(status().isOk())
        .andExpect(jsonField("ok", true))
        .andExpect(jsonField("objectKey", "dev/probe.txt"));
    org.mockito.Mockito.verify(admin).probeReadWrite(org.mockito.ArgumentMatchers.any());
  }

  private static BlobStoresController azureController(InMemoryBlobStoreDao dao) {
    return azureController(dao, new AzureStorageProperties());
  }

  private static BlobStoresController azureController(
      InMemoryBlobStoreDao dao, AzureStorageProperties defaults) {
    return azureController(dao, defaults, azureAdmin());
  }

  private static BlobStoresController azureController(
      InMemoryBlobStoreDao dao, AzureStorageProperties defaults, AzureBlobStoreAdmin admin) {
    return new BlobStoresController(dao, null, null, null, null, new S3StorageProperties(),
        admin, new AzureBlobStoreProvider(null, defaults), null, new MockEnvironment());
  }

  private static AzureBlobStoreAdmin azureAdmin() {
    AzureBlobStoreAdmin admin = mock(AzureBlobStoreAdmin.class);
    org.mockito.Mockito.when(admin.summary(org.mockito.ArgumentMatchers.any())).thenAnswer(invocation -> {
      AzureBlobStoreConfig config = invocation.getArgument(0);
      return new AzureContainerSummary(config.name(), "", config.accountName(), config.container(),
          "Started", true, 0, 0, "");
    });
    return admin;
  }

  private static String azureRequest(String name, String settings) {
    return "{\"name\":\"" + name + "\",\"type\":\"azure\",\"accountName\":\"myaccount\","
        + "\"bucket\":\"artifacts\"" + settings + "}";
  }

  private static BlobStoresController s3Controller(InMemoryBlobStoreDao dao, S3StorageProperties defaults,
      S3BlobStoreAdmin admin) {
    return new BlobStoresController(dao, admin, null, null, null, defaults, null, new MockEnvironment());
  }

  private static ResultMatcher jsonField(String key, Object value) {
    String expected = "\"" + key + "\":" + (value instanceof String ? "\"" + value + "\"" : value);
    return result -> assertTrue(result.getResponse().getContentAsString().contains(expected),
        result.getResponse().getContentAsString());
  }

  private static String s3Request(String name, String engine, String keys) {
    return "{\"name\":\"" + name + "\",\"type\":\"s3\",\"engine\":\"" + engine
        + "\",\"endpoint\":\"http://localhost:9000\",\"region\":\"us-east-1\",\"bucket\":\"bucket\"" + keys + "}";
  }

  @Test
  void productionFileBlobStoresRequireExplicitStrongConsistencySharedFilesystem() {
    InMemoryBlobStoreDao dao = new InMemoryBlobStoreDao();
    FileStorageProperties fileProperties = new FileStorageProperties();
    fileProperties.setBaseDir(tempDir.toString());
    FileBlobStorageFactory fileFactory = new FileBlobStorageFactory(fileProperties);
    FileBlobStorePathValidator pathValidator = new FileBlobStorePathValidator();
    MockEnvironment environment = new MockEnvironment();
    environment.setActiveProfiles("prod");
    BlobStoresController controller = new BlobStoresController(
        dao,
        null,
        new FileBlobStoreAdmin(pathValidator, fileFactory),
        fileFactory,
        pathValidator,
        new S3StorageProperties(),
        null,
        environment);

    ResponseStatusException productionDisabled = assertThrows(
        ResponseStatusException.class,
        () -> controller.create(fileRequest("disk", "hosted")));
    assertEquals(HttpStatus.BAD_REQUEST.value(), productionDisabled.getStatusCode().value());
    assertTrue(productionDisabled.getReason().contains("production-enabled"));

    fileProperties.setProductionEnabled(true);
    ResponseStatusException noSharedFilesystem = assertThrows(
        ResponseStatusException.class,
        () -> controller.create(fileRequest("disk", "hosted")));
    assertEquals(HttpStatus.BAD_REQUEST.value(), noSharedFilesystem.getStatusCode().value());
    assertTrue(noSharedFilesystem.getReason().contains("strong-consistency shared filesystem"));

    fileProperties.setSharedFilesystem(true);
    BlobStoresController.BlobStoreView created = controller.create(fileRequest("disk", "hosted"));

    assertEquals("file", created.type());
  }

  @Test
  void rendersBlobStoreValidationReasonForTheAdminUi() throws Exception {
    Path blockingFile = tempDir.resolve("blocking-file");
    Files.writeString(blockingFile, "not a directory");
    FileStorageProperties fileProperties = new FileStorageProperties();
    fileProperties.setBaseDir(blockingFile.toString());
    FileBlobStorageFactory fileFactory = new FileBlobStorageFactory(fileProperties);
    FileBlobStorePathValidator pathValidator = new FileBlobStorePathValidator();
    BlobStoresController controller = new BlobStoresController(
        new InMemoryBlobStoreDao(),
        null,
        null,
        fileFactory,
        pathValidator,
        new S3StorageProperties(),
        null,
        new MockEnvironment());

    var result = MockMvcBuilders.standaloneSetup(controller).build()
        .perform(post("/internal/blob-stores")
            .contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"name":"disk","type":"file","engine":"file","path":"default"}
                """))
        .andExpect(status().isBadRequest())
        .andReturn();

    String responseBody = result.getResponse().getContentAsString();
    assertTrue(responseBody.contains("\"message\":\"File blob store path cannot be created or written:"));
    assertTrue(responseBody.contains("default"));
  }

  @Test
  void fallsBackToStatusTextWhenResponseStatusReasonIsMissingOrBlank() {
    BlobStoresController controller = new BlobStoresController(
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);

    var missingReason = controller.handleResponseStatus(
        new ResponseStatusException(HttpStatus.BAD_REQUEST));
    var blankReason = controller.handleResponseStatus(
        new ResponseStatusException(HttpStatus.BAD_REQUEST, " "));

    assertEquals(HttpStatus.BAD_REQUEST, missingReason.getStatusCode());
    assertEquals(Map.of("message", "400 BAD_REQUEST"), missingReason.getBody());
    assertEquals(HttpStatus.BAD_REQUEST, blankReason.getStatusCode());
    assertEquals(Map.of("message", "400 BAD_REQUEST"), blankReason.getBody());
  }

  private static BlobStoresController.BlobStoreRequest fileRequest(String name, String path) {
    return new BlobStoresController.BlobStoreRequest(
        name,
        "file",
        "file",
        null,
        null,
        null,
        null,
        path,
        null,
        null,
        null);
  }

  private static BlobStoreRecord fileRecord(String name, String path) {
    return new BlobStoreRecord(
        null,
        name,
        "file",
        null,
        null,
        null,
        "",
        Map.of("engine", "file", "path", path));
  }

  private static final class EmptyBlobStoreDao extends BlobStoreDaoAdapter {
    EmptyBlobStoreDao() {
      super(null, null);
    }

    @Override
    public List<BlobStoreRecord> list() {
      return List.of();
    }
  }

  private static final class InMemoryBlobStoreDao extends BlobStoreDaoAdapter {
    private final Map<Long, BlobStoreRecord> records = new LinkedHashMap<>();
    private long nextId = 1;

    InMemoryBlobStoreDao() {
      super(null, null);
    }

    @Override
    public long insert(BlobStoreRecord record) {
      long id = nextId++;
      records.put(id, new BlobStoreRecord(
          id,
          record.name(),
          record.type(),
          record.endpoint(),
          record.region(),
          record.bucket(),
          record.prefix(),
          record.attributes()));
      return id;
    }

    @Override
    public void updateById(BlobStoreRecord record) {
      records.put(record.id(), record);
    }

    @Override
    public Optional<BlobStoreRecord> findById(long id) {
      return Optional.ofNullable(records.get(id));
    }

    @Override
    public Optional<BlobStoreRecord> findByName(String name) {
      return records.values().stream()
          .filter(record -> record.name().equals(name))
          .findFirst();
    }

    @Override
    public List<BlobStoreRecord> list() {
      return records.values().stream()
          .sorted(Comparator.comparing(BlobStoreRecord::name))
          .toList();
    }
  }
}
