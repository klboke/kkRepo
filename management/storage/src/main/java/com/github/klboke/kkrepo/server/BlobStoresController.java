package com.github.klboke.kkrepo.server;

import com.github.klboke.kkrepo.persistence.jdbc.api.BlobStoreDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.BlobStoreRecord;
import com.github.klboke.kkrepo.server.catalog.NexusFields;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.statistics.StorageStatisticsService;
import com.github.klboke.kkrepo.server.statistics.StorageStatisticsService.UsageSnapshot;
import com.github.klboke.kkrepo.server.statistics.StorageUsageResponse;
import com.github.klboke.kkrepo.server.statistics.StorageUsageResponse.BlobStoreUsage;
import com.github.klboke.kkrepo.core.blobstore.BlobStoreDescriptor;
import com.github.klboke.kkrepo.core.blobstore.BlobStoreTypes;
import com.github.klboke.kkrepo.storage.azure.AzureBlobStoreConfig;
import com.github.klboke.kkrepo.storage.azure.AzureBlobStoreProvider;
import com.github.klboke.kkrepo.storage.azure.AzureCredentialType;
import com.github.klboke.kkrepo.storage.azure.admin.AzureBlobStoreAdmin;
import com.github.klboke.kkrepo.storage.azure.admin.AzureContainerSummary;
import com.github.klboke.kkrepo.storage.azure.admin.AzureProbeResult;
import com.github.klboke.kkrepo.storage.file.FileBlobStoreConfig;
import com.github.klboke.kkrepo.storage.file.FileBlobStorePathValidator;
import com.github.klboke.kkrepo.storage.file.FileBlobStorageFactory;
import com.github.klboke.kkrepo.storage.file.admin.FileBlobStoreAdmin;
import com.github.klboke.kkrepo.storage.file.admin.FileBlobStoreAdmin.FileBlobStoreSummary;
import com.github.klboke.kkrepo.storage.file.admin.FileBlobStoreAdmin.FileProbeResult;
import com.github.klboke.kkrepo.storage.s3.Engine;
import com.github.klboke.kkrepo.storage.s3.S3BlobStoreConfig;
import com.github.klboke.kkrepo.storage.s3.S3BlobStoreProvider;
import com.github.klboke.kkrepo.storage.s3.S3CredentialSource;
import com.github.klboke.kkrepo.storage.s3.admin.S3BlobStoreAdmin;
import com.github.klboke.kkrepo.storage.s3.admin.S3BucketSummary;
import com.github.klboke.kkrepo.storage.s3.admin.S3ProbeResult;
import com.github.klboke.kkrepo.storage.s3.config.S3StorageProperties;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RegisterReflectionForBinding({
    BlobStoresController.BlobStoresResponse.class,
    BlobStoresController.BlobStoreView.class,
    BlobStoresController.BlobStoreRequest.class,
    BlobStoresController.BlobStoreSummary.class,
    BlobStoresController.BlobStoreProbeResult.class
})
@RestController
public class BlobStoresController {
  private final BlobStoreDao blobStoreDao;
  private final S3BlobStoreAdmin s3BlobStoreAdmin;
  private final FileBlobStoreAdmin fileBlobStoreAdmin;
  private final FileBlobStorageFactory fileBlobStorageFactory;
  private final FileBlobStorePathValidator filePathValidator;
  private final S3StorageProperties s3Properties;
  private final AzureBlobStoreAdmin azureBlobStoreAdmin;
  private final AzureBlobStoreProvider azureBlobStoreProvider;
  private final BlobStorageRegistry blobStorageRegistry;
  private final Environment environment;
  private StorageStatisticsService statistics;
  private BlobStoreDeletionService deletionService;

  @Autowired
  void setStorageStatistics(StorageStatisticsService statistics) {
    this.statistics = statistics;
  }

  @Autowired
  void setBlobStoreDeletionService(BlobStoreDeletionService deletionService) {
    this.deletionService = deletionService;
  }

  @GetMapping("/internal/blob-stores/statistics/usage")
  public UsageSnapshot<BlobStoreUsage> statistics() {
    // SecurityManagementFilter requires nexus:blobstores:read for this endpoint.
    // Read only the catalog here: the count request must never probe S3/OSS/File stores.
    return StorageUsageResponse.blobs(
        statistics.blobs(blobStoreRecords().stream().map(BlobStoreRecord::id).toList()));
  }

  /** Pre-Azure signature, retained for callers that configure only the S3 and file backends. */
  public BlobStoresController(
      BlobStoreDao blobStoreDao,
      S3BlobStoreAdmin s3BlobStoreAdmin,
      FileBlobStoreAdmin fileBlobStoreAdmin,
      FileBlobStorageFactory fileBlobStorageFactory,
      FileBlobStorePathValidator filePathValidator,
      S3StorageProperties s3Properties,
      BlobStorageRegistry blobStorageRegistry,
      Environment environment) {
    this(blobStoreDao, s3BlobStoreAdmin, fileBlobStoreAdmin, fileBlobStorageFactory, filePathValidator,
        s3Properties, null, null, blobStorageRegistry, environment);
  }

  @Autowired
  public BlobStoresController(
      BlobStoreDao blobStoreDao,
      S3BlobStoreAdmin s3BlobStoreAdmin,
      FileBlobStoreAdmin fileBlobStoreAdmin,
      FileBlobStorageFactory fileBlobStorageFactory,
      FileBlobStorePathValidator filePathValidator,
      S3StorageProperties s3Properties,
      AzureBlobStoreAdmin azureBlobStoreAdmin,
      AzureBlobStoreProvider azureBlobStoreProvider,
      BlobStorageRegistry blobStorageRegistry,
      Environment environment) {
    this.blobStoreDao = blobStoreDao;
    this.s3BlobStoreAdmin = s3BlobStoreAdmin;
    this.fileBlobStoreAdmin = fileBlobStoreAdmin;
    this.fileBlobStorageFactory = fileBlobStorageFactory;
    this.filePathValidator = filePathValidator;
    this.s3Properties = s3Properties;
    this.azureBlobStoreAdmin = azureBlobStoreAdmin;
    this.azureBlobStoreProvider = azureBlobStoreProvider;
    this.blobStorageRegistry = blobStorageRegistry;
    this.environment = environment;
  }

  @GetMapping("/internal/blob-stores")
  public BlobStoresResponse list() {
    List<BlobStoreRecord> records = blobStoreRecords();
    List<BlobStoreView> stores = new ArrayList<>();
    for (BlobStoreRecord record : records) {
      boolean configured = isConfigured(record);
      stores.add(toView(
          record,
          summary(record),
          configured,
          "database"));
    }
    return new BlobStoresResponse(stores);
  }

  @PostMapping("/internal/blob-stores")
  public BlobStoreView create(@RequestBody BlobStoreRequest request) {
    String name = required(request.name(), "name");
    if (blobStoreDao.findByName(name).isPresent()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Blob store name already exists");
    }
    BlobStoreRecord stored = insertStore(toCreateRecord(name, request));
    return toView(stored, summary(stored), isConfigured(stored), "database");
  }

  private BlobStoreRecord insertStore(BlobStoreRecord record) {
    validateFileRecord(record);
    validateAzureRecord(record);
    BlobStoreRecord stored = blobStoreDao.findById(blobStoreDao.insert(record)).orElseThrow();
    refreshBlobStoreCatalog();
    return stored;
  }

  @PutMapping("/internal/blob-stores/{id}")
  public BlobStoreView update(@PathVariable("id") long id, @RequestBody BlobStoreRequest request) {
    BlobStoreRecord existing = blobStoreDao.findById(id)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Blob store not found"));
    BlobStoreRecord updated = NexusBlobStores.withQuota(toUpdateRecord(existing, request), NexusBlobStores.quota(existing));
    updateStore(updated);
    BlobStoreRecord stored = blobStoreDao.findById(id).orElseThrow();
    return toView(stored, summary(stored), isConfigured(stored), "database");
  }

  private void updateStore(BlobStoreRecord updated) {
    validateFileRecord(updated);
    validateAzureRecord(updated);
    blobStoreDao.updateById(updated);
    refreshBlobStoreCatalog();
  }

  @GetMapping("/service/rest/v1/blobstores")
  public List<Map<String, Object>> nexusStores() {
    List<BlobStoreRecord> records = blobStoreDao.list();
    var usage = statistics.blobs(records.stream().map(BlobStoreRecord::id).toList()).usage();
    return records.stream().map(store -> {
      var size = usage.get(store.id());
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("name", store.name());
      row.put("type", NexusBlobStores.label(store.type()));
      row.put("softQuota", NexusBlobStores.quota(store));
      row.put("blobCount", size.blobCount());
      row.put("totalSizeInBytes", size.totalBytes());
      long available = availableSpace(store);
      row.put("availableSpaceInBytes", available);
      row.put("unavailable", isFileStore(store) && available < 0);
      return row;
    }).toList();
  }

  private long availableSpace(BlobStoreRecord record) {
    if (!isFileStore(record)) return -1;
    try {
      return java.nio.file.Files.getFileStore(toFileConfig(record).root()).getUsableSpace();
    } catch (java.io.IOException | SecurityException unavailable) {
      return -1;
    }
  }

  @GetMapping("/service/rest/v1/blobstores/{name}/quota-status")
  public Map<String, Object> quotaStatus(@PathVariable("name") String name) {
    var store = namedStore(null, name);
    var quota = NexusBlobStores.quota(store);
    boolean violation = false;
    String message = "Blob store " + name + " has no quota";
    if (quota != null) {
      long limit = ((Number) quota.get("limit")).longValue();
      boolean remaining = "spaceRemainingQuota".equals(quota.get("type"));
      if (remaining) {
        long free = availableSpace(store);
        if (free < 0) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        violation = free < limit;
      } else {
        var used = statistics.blobs(List.of(store.id())).usage().get(store.id()).totalBytes();
        violation = used.compareTo(java.math.BigInteger.valueOf(limit)) > 0;
      }
      message = "Blob store " + name + (violation ? " exceeds " : " is within ") + quota.get("type") + " " + limit;
    }
    return Map.of("blobStoreName", name, "isViolation", violation, "message", message);
  }

  @GetMapping("/service/rest/v1/blobstores/{type}/{name}")
  public Map<String, Object> nexusStore(@PathVariable("type") String type, @PathVariable("name") String name) {
    var record = namedStore(type, name);
    // A Terraform refresh only needs configuration. Avoid probing every bucket on every plan.
    return NexusBlobStores.configuration(toView(record, null, isConfigured(record), "database"), record);
  }

  @PostMapping("/service/rest/v1/blobstores/{type}")
  public ResponseEntity<Void> createNexusStore(@PathVariable("type") String type,
      @RequestBody Map<String, Object> body) {
    var input = new NexusFields(body);
    String name = input.required("name");
    var request = NexusBlobStores.request(type, name, input, false);
    if (blobStoreDao.findByName(name).isPresent()) throw NexusFields.invalid("name");
    try {
      insertStore(NexusBlobStores.withQuota(toCreateRecord(name, request), NexusBlobStores.requestQuota(input)));
    } catch (org.springframework.dao.DuplicateKeyException conflict) {
      throw NexusFields.invalid("name");
    }
    return ResponseEntity.status("file".equals(type) ? HttpStatus.NO_CONTENT : HttpStatus.CREATED).build();
  }

  @PutMapping("/service/rest/v1/blobstores/{type}/{name}")
  public ResponseEntity<Void> updateNexusStore(@PathVariable("type") String type,
      @PathVariable("name") String name, @RequestBody Map<String, Object> body) {
    var existing = namedStore(type, name);
    var input = new NexusFields(body);
    var request = NexusBlobStores.request(type, name, input, true);
    var updated = toUpdateRecord(existing, request);
    updateStore(NexusBlobStores.withQuota(updated, NexusBlobStores.requestQuota(input)));
    return ResponseEntity.noContent().build();
  }

  @DeleteMapping("/service/rest/v1/blobstores/{name}")
  public ResponseEntity<Void> deleteNexusStore(@PathVariable("name") String name) {
    try {
      return delete(namedStore(null, name).id());
    } catch (ResponseStatusException error) {
      if (error.getStatusCode() != HttpStatus.CONFLICT) throw error;
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, error.getReason());
    }
  }

  private BlobStoreRecord namedStore(String type, String name) {
    if (type != null) NexusBlobStores.label(type);
    return blobStoreDao.findByName(name).filter(store -> type == null || type.equals(store.type()))
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Blob store not found"));
  }

  private List<BlobStoreRecord> blobStoreRecords() {
    if (blobStorageRegistry == null) {
      return blobStoreDao.list();
    }
    return blobStorageRegistry.records();
  }

  private void refreshBlobStoreCatalog() {
    if (blobStorageRegistry != null) {
      blobStorageRegistry.refreshAllAndBroadcast();
    }
  }

  @PostMapping("/internal/blob-stores/{id}/check")
  public BlobStoreProbeResult check(@PathVariable("id") long id) {
    BlobStoreRecord record = blobStoreDao.findById(id)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Blob store not found"));
    if (isFileStore(record)) {
      return toProbeResult(fileBlobStoreAdmin.probeReadWrite(toFileConfig(record)));
    }
    if (isAzureStore(record)) {
      return toProbeResult(azureBlobStoreAdmin.probeReadWrite(toAzureConfig(record)));
    }
    return toProbeResult(s3BlobStoreAdmin.probeReadWrite(toS3Config(record)));
  }

  @DeleteMapping("/internal/blob-stores/{id}")
  public ResponseEntity<Void> delete(@PathVariable("id") long id) {
    deletionService.deleteEmpty(id);
    return ResponseEntity.noContent().build();
  }

  @ExceptionHandler(ResponseStatusException.class)
  public ResponseEntity<Map<String, String>> handleResponseStatus(ResponseStatusException error) {
    String message = error.getReason();
    if (message == null || message.isBlank()) {
      message = error.getStatusCode().toString();
    }
    return ResponseEntity.status(error.getStatusCode()).body(Map.of("message", message));
  }

  private BlobStoreRecord toCreateRecord(String name, BlobStoreRequest request) {
    if (isFileRequest(request)) {
      return new BlobStoreRecord(
          null,
          name,
          FileBlobStoreConfig.TYPE,
          null,
          null,
          null,
          "",
          fileAttributes(required(request.path(), "path")));
    }
    if (isAzureRequest(request)) {
      return new BlobStoreRecord(
          null,
          name,
          BlobStoreTypes.AZURE,
          valueOrDefault(request.endpoint(), null),
          null,
          required(azureContainer(request), "bucket"),
          valueOrDefault(request.prefix(), ""),
          azureAttributes(request, null, nodeDefaultAzureCredentialType()));
    }
    String engine = normalizeS3Engine(valueOrDefault(request.engine(), s3Properties.getEngine()));
    S3CredentialSource source = credentialSource(request, null);
    return new BlobStoreRecord(
        null,
        name,
        "s3",
        required(request.endpoint(), "endpoint"),
        valueOrDefault(request.region(), s3Properties.getRegion()),
        required(request.bucket(), "bucket"),
        valueOrDefault(request.prefix(), ""),
        s3Attributes(
            engine, source,
            createCredential(request.accessKey(), "accessKey", source),
            createCredential(request.secretKey(), "secretKey", source),
            request.pathStyleAccess() == null ? s3Properties.isPathStyleAccess() : request.pathStyleAccess(),
            request.multipartThresholdBytes() == null
                ? s3Properties.getMultipartThresholdBytes()
                : request.multipartThresholdBytes(),
            request.multipartPartSizeBytes() == null
                ? s3Properties.getMultipartPartSizeBytes()
                : request.multipartPartSizeBytes(),
            request.multipartConcurrency() == null
                ? s3Properties.getMultipartConcurrency()
                : request.multipartConcurrency()));
  }

  private BlobStoreRecord toUpdateRecord(BlobStoreRecord existing, BlobStoreRequest request) {
    // Changing the client for the same store id would reinterpret existing blob references,
    // including soft-deleted blobs that are still waiting for GC.
    String engine = storedEngine(existing);
    requireSameBackend(request, engine);
    if (FileBlobStoreConfig.ENGINE.equals(engine)) {
      return existing.withSettings(
          null,
          null,
          null,
          "",
          fileAttributes(valueOrDefault(
              request.path(),
              stringAttr(existing.attributes(), FileBlobStoreConfig.ATTR_PATH, ""))));
    }
    if (BlobStoreTypes.AZURE.equals(engine)) {
      return existing.withSettings(
          // Omitted keeps the stored value; an explicit blank clears it so the endpoint is derived
          // again and the prefix is removed.
          request.endpoint() == null ? existing.endpoint() : valueOrDefault(request.endpoint(), null),
          null,
          required(valueOrDefault(azureContainer(request), existing.bucket()), "bucket"),
          request.prefix() == null
              ? (existing.prefix() == null ? "" : existing.prefix())
              : request.prefix().trim(),
          azureAttributes(request, existing, nodeDefaultAzureCredentialType()));
    }
    S3CredentialSource source = credentialSource(request, existing);
    return existing.withSettings(
        required(request.endpoint(), "endpoint"),
        valueOrDefault(request.region(), s3Properties.getRegion()),
        required(request.bucket(), "bucket"),
        valueOrDefault(request.prefix(), ""),
        s3Attributes(
            engine, source,
            updateCredential(request.accessKey(), "accessKey", source, existing, s3Properties.getAccessKey()),
            updateCredential(request.secretKey(), "secretKey", source, existing, s3Properties.getSecretKey()),
            request.pathStyleAccess() == null
                ? boolAttr(existing.attributes(), "pathStyleAccess", s3Properties.isPathStyleAccess())
                : request.pathStyleAccess(),
            request.multipartThresholdBytes() == null
                ? longAttr(existing.attributes(), "multipartThresholdBytes", s3Properties.getMultipartThresholdBytes())
                : request.multipartThresholdBytes(),
            request.multipartPartSizeBytes() == null
                ? longAttr(existing.attributes(), "multipartPartSizeBytes", s3Properties.getMultipartPartSizeBytes())
                : request.multipartPartSizeBytes(),
            request.multipartConcurrency() == null
                ? intAttr(existing.attributes(), "multipartConcurrency", s3Properties.getMultipartConcurrency())
                : request.multipartConcurrency()));
  }

  private void validateFileRecord(BlobStoreRecord record) {
    if (!isFileStore(record)) {
      return;
    }
    try {
      validateFileStoragePolicy();
      FileBlobStoreConfig config = toFileConfig(record);
      List<FileBlobStoreConfig> existing = blobStoreDao.list().stream()
          .filter(BlobStoresController::isFileStore)
          .map(this::toFileConfig)
          .toList();
      filePathValidator.validate(config, existing);
    } catch (IllegalArgumentException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
    }
  }

  private void validateFileStoragePolicy() {
    var properties = fileBlobStorageFactory.properties();
    if (!properties.isEnabled()) {
      throw new IllegalArgumentException("File blob stores are disabled on this node");
    }
    if (isProductionProfile() && !properties.isProductionEnabled()) {
      throw new IllegalArgumentException(
          "File blob stores in production require kkrepo.storage.file.production-enabled=true");
    }
    if (isProductionProfile() && !properties.isSharedFilesystem()) {
      throw new IllegalArgumentException(
          "File blob stores in production require a strong-consistency shared filesystem such as NAS");
    }
  }

  private boolean isProductionProfile() {
    if (environment == null) {
      return false;
    }
    for (String profile : environment.getActiveProfiles()) {
      String normalized = normalize(profile);
      if ("prod".equals(normalized) || "production".equals(normalized)) {
        return true;
      }
    }
    return false;
  }

  private BlobStoreSummary summary(BlobStoreRecord record) {
    try {
      if (isFileStore(record)) {
        return toSummary(fileBlobStoreAdmin.summary(toFileConfig(record)));
      }
      if (isAzureStore(record)) {
        return toSummary(azureBlobStoreAdmin.summary(toAzureConfig(record)));
      }
      return toSummary(s3BlobStoreAdmin.summary(toS3Config(record)));
    } catch (RuntimeException e) {
      return new BlobStoreSummary(
          record.name(),
          record.endpoint(),
          record.region(),
          record.bucket(),
          path(record),
          "",
          "Unavailable",
          false,
          0,
          0,
          e.getMessage());
    }
  }

  private S3BlobStoreConfig toS3Config(BlobStoreRecord record) {
    return S3BlobStoreProvider.configFor(toDescriptor(record), s3Properties);
  }

  private FileBlobStoreConfig toFileConfig(BlobStoreRecord record) {
    return fileBlobStorageFactory.configFor(
        record.id() == null ? 0 : record.id(),
        record.name(),
        required(path(record), "path"));
  }

  private boolean isConfigured(BlobStoreRecord record) {
    return !isFileStore(record) && !isAzureStore(record) && record.name().equals(s3Properties.getName());
  }

  private static Map<String, Object> s3Attributes(
      String engine,
      S3CredentialSource source,
      String accessKey,
      String secretKey,
      boolean pathStyleAccess,
      long multipartThresholdBytes,
      long multipartPartSizeBytes,
      int multipartConcurrency) {
    try {
      source = S3CredentialSource.resolve(engine, source, accessKey, secretKey);
    } catch (IllegalArgumentException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
    }
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("engine", normalizeS3Engine(engine));
    if (source.isOssRole()) attributes.put("credentialSource", source.id());
    attributes.put("accessKey", accessKey);
    attributes.put("secretKey", secretKey);
    attributes.put("pathStyleAccess", pathStyleAccess);
    attributes.put("multipartThresholdBytes", Math.max(0, multipartThresholdBytes));
    attributes.put("multipartPartSizeBytes", Math.max(5L * 1024 * 1024, multipartPartSizeBytes));
    attributes.put("multipartConcurrency", Math.max(1, multipartConcurrency));
    return attributes;
  }

  private static S3CredentialSource credentialSource(BlobStoreRequest request, BlobStoreRecord existing) {
    String source = request.credentialSource();
    if (existing != null && (source == null || source.isBlank())) {
      // A settings-only PUT must preserve the selected OSS role, even with blank key inputs.
      source = stringAttr(existing.attributes(), "credentialSource", "");
    }
    try {
      return S3CredentialSource.parse(source);
    } catch (IllegalArgumentException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
    }
  }

  private static String createCredential(String value, String field, S3CredentialSource source) {
    if (source == S3CredentialSource.DEFAULT) return "";
    return source == S3CredentialSource.STATIC ? required(value, field) : valueOrDefault(value, "");
  }

  private static String updateCredential(
      String value, String field, S3CredentialSource source, BlobStoreRecord existing, String fallback) {
    // An explicit role or AWS default clears both keys, including any legacy global fallback.
    if (source != null && source != S3CredentialSource.STATIC) {
      return createCredential(value, field, source);
    }
    String resolved = valueOrDefault(value,
        S3BlobStoreConfig.credentialAttribute(existing.attributes(), field, fallback));
    return source == S3CredentialSource.STATIC ? required(resolved, field) : resolved;
  }

  private static Map<String, Object> fileAttributes(String path) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("engine", FileBlobStoreConfig.ENGINE);
    attributes.put(FileBlobStoreConfig.ATTR_PATH, path);
    return attributes;
  }

  private static String required(String value, String field) {
    if (value == null || value.isBlank()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, field + " is required");
    }
    return value.trim();
  }

  private static String valueOrDefault(String value, String fallback) {
    return value == null || value.isBlank() ? fallback : value.trim();
  }

  private static String stringAttr(Map<String, Object> attributes, String key, String fallback) {
    if (attributes == null) return fallback;
    Object value = attributes.get(key);
    return value == null || value.toString().isBlank() ? fallback : value.toString();
  }

  private static boolean boolAttr(Map<String, Object> attributes, String key, boolean fallback) {
    if (attributes == null) return fallback;
    Object value = attributes.get(key);
    if (value == null) return fallback;
    if (value instanceof Boolean b) return b;
    return Boolean.parseBoolean(value.toString());
  }

  private static int intAttr(Map<String, Object> attributes, String key, int fallback) {
    if (attributes == null) return fallback;
    Object value = attributes.get(key);
    if (value == null) return fallback;
    if (value instanceof Number n) return n.intValue();
    try {
      return Integer.parseInt(value.toString());
    } catch (RuntimeException ignored) {
      return fallback;
    }
  }

  private static long longAttr(Map<String, Object> attributes, String key, long fallback) {
    if (attributes == null) return fallback;
    Object value = attributes.get(key);
    if (value == null) return fallback;
    if (value instanceof Number n) return n.longValue();
    try {
      return Long.parseLong(value.toString());
    } catch (RuntimeException ignored) {
      return fallback;
    }
  }

  private BlobStoreView toView(
      BlobStoreRecord record,
      BlobStoreSummary summary,
      boolean configured,
      String source) {
    String engine = storedEngine(record);
    boolean fileStore = FileBlobStoreConfig.ENGINE.equals(engine);
    boolean azureStore = BlobStoreTypes.AZURE.equals(engine);
    AzureBlobStoreConfig azureConfig = azureStore ? toAzureConfig(record) : null;
    // S3-only settings stay absent for other backends instead of reporting misleading defaults.
    boolean s3Store = !fileStore && !azureStore;
    boolean accessConfigured = s3Store && !S3BlobStoreConfig.credentialAttribute(
        record.attributes(), "accessKey", s3Properties.getAccessKey()).isBlank();
    boolean secretConfigured = s3Store && !S3BlobStoreConfig.credentialAttribute(
        record.attributes(), "secretKey", s3Properties.getSecretKey()).isBlank();
    return new BlobStoreView(
        record.id(),
        record.name(),
        record.type(),
        engine,
        lifecycleState(record, configured, summary),
        record.endpoint(),
        record.region(),
        record.bucket(),
        record.prefix(),
        fileStore ? path(record) : "",
        summary == null ? "" : summary.resolvedPath(),
        s3Store && boolAttr(record.attributes(), "pathStyleAccess", s3Properties.isPathStyleAccess()),
        s3Store ? longAttr(record.attributes(), "multipartThresholdBytes", s3Properties.getMultipartThresholdBytes()) : 0,
        s3Store ? longAttr(record.attributes(), "multipartPartSizeBytes", s3Properties.getMultipartPartSizeBytes()) : 0,
        s3Store ? intAttr(record.attributes(), "multipartConcurrency", s3Properties.getMultipartConcurrency()) : 0,
        configured,
        source,
        summary != null && summary.bucketExists(),
        summary == null ? 0 : summary.objectCount(),
        summary == null ? 0 : summary.totalSize(),
        "",
        accessConfigured,
        secretConfigured,
        summary == null ? "" : summary.message(),
        fileStore
            ? ""
            : azureStore
                ? azureConfig.credentialType().id()
                : stringAttr(record.attributes(), "credentialSource",
                    accessConfigured || secretConfigured ? "static" : "default"),
        azureConfig == null ? "" : azureConfig.accountName(),
        azureConfig == null ? "" : azureConfig.clientId(),
        azureConfig == null ? "" : azureConfig.tenantId(),
        azureConfig == null ? "" : azureConfig.tokenFilePath(),
        azureConfig != null && !azureConfig.accountKey().isBlank(),
        azureConfig != null && !azureConfig.sasToken().isBlank());
  }

  private static String lifecycleState(BlobStoreRecord record, boolean configured, BlobStoreSummary summary) {
    if (record.id() == null && configured) {
      return "Configured";
    }
    if (summary != null && summary.state() != null && !summary.state().isBlank()) {
      return summary.state();
    }
    return "Started";
  }

  private static BlobStoreSummary toSummary(S3BucketSummary summary) {
    return new BlobStoreSummary(
        summary.name(),
        summary.endpoint(),
        summary.region(),
        summary.bucket(),
        "",
        "",
        summary.state(),
        summary.bucketExists(),
        summary.objectCount(),
        summary.totalSize(),
        summary.message());
  }

  private static BlobStoreSummary toSummary(FileBlobStoreSummary summary) {
    return new BlobStoreSummary(
        summary.name(),
        "",
        "",
        "",
        summary.path(),
        summary.resolvedPath(),
        summary.state(),
        summary.exists(),
        summary.objectCount(),
        summary.totalSize(),
        summary.message());
  }

  private static BlobStoreProbeResult toProbeResult(S3ProbeResult result) {
    return new BlobStoreProbeResult(
        result.ok(),
        result.objectKey(),
        result.message(),
        toSummary(result.summary()));
  }

  private static BlobStoreProbeResult toProbeResult(FileProbeResult result) {
    return new BlobStoreProbeResult(
        result.ok(),
        result.objectKey(),
        result.message(),
        toSummary(result.summary()));
  }

  private String storedEngine(BlobStoreRecord record) {
    if (isFileStore(record)) return FileBlobStoreConfig.ENGINE;
    if (isAzureStore(record)) return BlobStoreTypes.AZURE;
    return normalizeS3Engine(stringAttr(record.attributes(), "engine", s3Properties.getEngine()));
  }

  private static void requireSameBackend(BlobStoreRequest request, String engine) {
    String type = switch (engine) {
      case BlobStoreTypes.FILE, BlobStoreTypes.AZURE -> engine;
      default -> BlobStoreTypes.S3;
    };
    String requestedType = normalizeBackend(request.type());
    String requestedEngine = Engine.parse(request.engine()).map(Engine::id)
        .orElseGet(() -> normalizeBackend(request.engine()));
    if ((!requestedType.isEmpty() && !type.equals(requestedType))
        || (!requestedEngine.isEmpty() && !engine.equals(requestedEngine))) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "Blob store type and engine cannot be changed after creation. Create a new blob store instead.");
    }
  }

  private static String normalizeBackend(String value) {
    String normalized = normalize(value);
    return isAzureKeyword(normalized) ? BlobStoreTypes.AZURE : normalized;
  }

  private static boolean isFileRequest(BlobStoreRequest request) {
    return FileBlobStoreConfig.TYPE.equals(normalize(request.type()))
        || FileBlobStoreConfig.ENGINE.equals(normalize(request.engine()));
  }

  private boolean isAzureStore(BlobStoreRecord record) {
    return azureBlobStoreProvider != null && azureBlobStoreProvider.supports(toDescriptor(record));
  }

  private static boolean isAzureRequest(BlobStoreRequest request) {
    return isAzureKeyword(normalize(request.type())) || isAzureKeyword(normalize(request.engine()));
  }

  private static boolean isAzureKeyword(String value) {
    return BlobStoreTypes.AZURE.equals(value) || "azure-blob".equals(value);
  }

  private AzureBlobStoreConfig toAzureConfig(BlobStoreRecord record) {
    return azureBlobStoreProvider.configFor(toDescriptor(record));
  }

  private static BlobStoreDescriptor toDescriptor(BlobStoreRecord record) {
    return new BlobStoreDescriptor(
        record.id() == null ? 0 : record.id(),
        record.name(),
        record.type(),
        record.endpoint(),
        record.region(),
        record.bucket(),
        record.prefix(),
        record.attributes());
  }

  private void validateAzureRecord(BlobStoreRecord record) {
    if (!isAzureStore(record)) {
      return;
    }
    try {
      toAzureConfig(record).validate();
    } catch (IllegalArgumentException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
    }
  }

  private static String azureContainer(BlobStoreRequest request) {
    return valueOrDefault(request.container(), request.bucket());
  }

  /** {@code kkrepo.storage.azure.credential-type}, used when neither request nor store names a mode. */
  private AzureCredentialType nodeDefaultAzureCredentialType() {
    return azureBlobStoreProvider == null
        ? AzureCredentialType.DEFAULT
        : azureBlobStoreProvider.defaultCredentialType();
  }

  private static Map<String, Object> azureAttributes(
      BlobStoreRequest request, BlobStoreRecord existing, AzureCredentialType nodeDefault) {
    Map<String, Object> previous =
        existing == null || existing.attributes() == null ? Map.of() : existing.attributes();
    AzureCredentialType credentialType = azureCredentialType(request, previous, nodeDefault);
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("engine", BlobStoreTypes.AZURE);
    attributes.put(AzureBlobStoreProvider.ATTR_CREDENTIAL_TYPE, credentialType.id());
    attributes.put(AzureBlobStoreProvider.ATTR_ACCOUNT_NAME, azureValue(
        request.accountName(), previous, AzureBlobStoreProvider.ATTR_ACCOUNT_NAME, true));
    attributes.put(AzureBlobStoreProvider.ATTR_CLIENT_ID, azureValue(
        request.clientId(), previous, AzureBlobStoreProvider.ATTR_CLIENT_ID,
        credentialType.usesClientId()));
    attributes.put(AzureBlobStoreProvider.ATTR_TENANT_ID, azureValue(
        request.tenantId(), previous, AzureBlobStoreProvider.ATTR_TENANT_ID,
        credentialType.usesTenant()));
    attributes.put(AzureBlobStoreProvider.ATTR_TOKEN_FILE_PATH, azureValue(
        request.tokenFilePath(), previous, AzureBlobStoreProvider.ATTR_TOKEN_FILE_PATH,
        credentialType.usesTokenFilePath()));
    attributes.put(AzureBlobStoreProvider.ATTR_AUTHORITY_HOST, azureValue(
        request.authorityHost(), previous, AzureBlobStoreProvider.ATTR_AUTHORITY_HOST,
        credentialType.usesTenant()));
    putAzureSecret(attributes, AzureBlobStoreProvider.ATTR_ACCOUNT_KEY, request.accountKey(), previous,
        credentialType == AzureCredentialType.ACCOUNT_KEY);
    putAzureSecret(attributes, AzureBlobStoreProvider.ATTR_SAS_TOKEN, request.sasToken(), previous,
        credentialType == AzureCredentialType.SAS);
    return attributes;
  }

  /**
   * An explicit mode is parsed strictly so a typo is rejected instead of silently selecting the
   * default chain. An omitted mode keeps the stored one, and a new store takes the node default.
   */
  private static AzureCredentialType azureCredentialType(
      BlobStoreRequest request, Map<String, Object> previous, AzureCredentialType nodeDefault) {
    if (request.credentialType() == null || request.credentialType().isBlank()) {
      String stored = stringAttr(previous, AzureBlobStoreProvider.ATTR_CREDENTIAL_TYPE, "");
      return stored.isEmpty() ? nodeDefault : AzureCredentialType.fromValue(stored);
    }
    try {
      return AzureCredentialType.parse(request.credentialType());
    } catch (IllegalArgumentException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
    }
  }

  /**
   * An omitted field keeps the stored value and an explicit blank clears it. Settings the selected
   * credential mode does not read are dropped so no misleading value is left on the store.
   */
  private static String azureValue(
      String requested, Map<String, Object> previous, String key, boolean used) {
    if (!used) {
      return "";
    }
    return requested == null ? stringAttr(previous, key, "") : requested.trim();
  }

  /**
   * Secrets follow the S3 edit contract: a blank or omitted value keeps the stored secret, so the
   * admin console can leave the field empty on edit. Without a stored secret the attribute is left
   * absent, so the provider applies the node default ({@code kkrepo.storage.azure.account-key} or
   * {@code sas-token}). A mode that cannot use the secret stores an explicit blank instead, which
   * clears it when switching to a platform identity and keeps a node default from leaking in.
   */
  private static void putAzureSecret(
      Map<String, Object> attributes, String key, String requested, Map<String, Object> previous,
      boolean used) {
    if (!used) {
      attributes.put(key, "");
      return;
    }
    String secret = valueOrDefault(requested, stringAttr(previous, key, ""));
    if (!secret.isEmpty()) {
      attributes.put(key, secret);
    }
  }

  private static BlobStoreSummary toSummary(AzureContainerSummary summary) {
    return new BlobStoreSummary(
        summary.name(),
        summary.endpoint(),
        "",
        summary.container(),
        "",
        "",
        summary.state(),
        summary.containerExists(),
        summary.objectCount(),
        summary.totalSize(),
        summary.message());
  }

  private static BlobStoreProbeResult toProbeResult(AzureProbeResult result) {
    return new BlobStoreProbeResult(
        result.ok(),
        result.objectKey(),
        result.message(),
        toSummary(result.summary()));
  }

  private static boolean isFileStore(BlobStoreRecord record) {
    return FileBlobStoreConfig.isFileStore(record.type(), record.attributes());
  }

  private static String path(BlobStoreRecord record) {
    return stringAttr(record.attributes(), FileBlobStoreConfig.ATTR_PATH, "");
  }

  private static String normalize(String value) {
    return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
  }

  private static String normalizeS3Engine(String value) {
    return Engine.fromValue(value).id();
  }

  public record BlobStoresResponse(List<BlobStoreView> stores) {
  }

  public record BlobStoreView(
      Long id,
      String name,
      String type,
      String engine,
      String state,
      String endpoint,
      String region,
      String bucket,
      String prefix,
      String path,
      String resolvedPath,
      boolean pathStyleAccess,
      long multipartThresholdBytes,
      long multipartPartSizeBytes,
      int multipartConcurrency,
      boolean configured,
      String source,
      boolean bucketExists,
      long objectCount,
      long totalSize,
      String accessKey,
      boolean accessKeyConfigured,
      boolean secretConfigured,
      String message,
      String credentialSource,
      String accountName,
      String clientId,
      String tenantId,
      String tokenFilePath,
      boolean accountKeyConfigured,
      boolean sasTokenConfigured) {
  }

  public record BlobStoreRequest(
      String name,
      String type,
      String engine,
      String endpoint,
      String region,
      String bucket,
      String prefix,
      String path,
      String accessKey,
      String secretKey,
      Boolean pathStyleAccess,
      Long multipartThresholdBytes,
      Long multipartPartSizeBytes,
      Integer multipartConcurrency,
      String credentialSource,
      String accountName,
      String container,
      String credentialType,
      String accountKey,
      String sasToken,
      String clientId,
      String tenantId,
      String tokenFilePath,
      String authorityHost) {
    public BlobStoreRequest(
        String name, String type, String engine, String endpoint, String region, String bucket,
        String prefix, String path, String accessKey, String secretKey, Boolean pathStyleAccess,
        Long multipartThresholdBytes, Long multipartPartSizeBytes, Integer multipartConcurrency,
        String credentialSource) {
      this(name, type, engine, endpoint, region, bucket, prefix, path, accessKey, secretKey, pathStyleAccess,
          multipartThresholdBytes, multipartPartSizeBytes, multipartConcurrency, credentialSource,
          null, null, null, null, null, null, null, null, null);
    }

    public BlobStoreRequest(
        String name, String type, String engine, String endpoint, String region, String bucket,
        String prefix, String path, String accessKey, String secretKey, Boolean pathStyleAccess,
        Long multipartThresholdBytes, Long multipartPartSizeBytes, Integer multipartConcurrency) {
      this(name, type, engine, endpoint, region, bucket, prefix, path, accessKey, secretKey, pathStyleAccess,
          multipartThresholdBytes, multipartPartSizeBytes, multipartConcurrency, null);
    }

    public BlobStoreRequest(
        String name,
        String type,
        String engine,
        String endpoint,
        String region,
        String bucket,
        String prefix,
        String path,
        String accessKey,
        String secretKey,
        Boolean pathStyleAccess) {
      this(name, type, engine, endpoint, region, bucket, prefix, path, accessKey, secretKey, pathStyleAccess,
          null, null, null, null);
    }
  }

  public record BlobStoreSummary(
      String name,
      String endpoint,
      String region,
      String bucket,
      String path,
      String resolvedPath,
      String state,
      boolean bucketExists,
      long objectCount,
      long totalSize,
      String message) {
  }

  public record BlobStoreProbeResult(
      boolean ok,
      String objectKey,
      String message,
      BlobStoreSummary summary) {
  }
}
