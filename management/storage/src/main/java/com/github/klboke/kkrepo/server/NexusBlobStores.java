package com.github.klboke.kkrepo.server;

import static com.github.klboke.kkrepo.server.catalog.NexusFields.invalid;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.BlobStoreRecord;
import com.github.klboke.kkrepo.server.BlobStoresController.BlobStoreRequest;
import com.github.klboke.kkrepo.server.BlobStoresController.BlobStoreView;
import com.github.klboke.kkrepo.server.catalog.NexusFields;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Nexus uses store names and backend-specific configuration, never kkRepo database IDs. */
final class NexusBlobStores {
  private NexusBlobStores() {}

  static String label(String type) {
    return switch (type) {
      case "file" -> "File";
      case "s3" -> "S3";
      case "azure" -> "Azure";
      default -> throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED, "Unsupported blob store type");
    };
  }

  static BlobStoreRequest request(String type, String name, NexusFields input, boolean update) {
    if (input.has("name") && !name.equals(input.text("name"))) throw invalid("name");
    if (name.isBlank() || name.contains("/") || !name.equals(name.trim())) throw invalid("name");
    return switch (type) {
      case "file" -> new BlobStoreRequest(name, type, null, null, null, null, null,
          input.required("path"), null, null, null);
      case "s3" -> s3(name, input.section("bucketConfiguration"), update);
      case "azure" -> azure(name, input.section("bucketConfiguration"));
      default -> throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED, "Unsupported blob store type");
    };
  }

  private static BlobStoreRequest s3(String name, NexusFields config, boolean update) {
    NexusFields bucket = config.section("bucket");
    String region = bucket.required("region");
    if (!region.matches("[a-z0-9-]+")) throw invalid("bucket.region");
    NexusFields security = config.section(config.has("security") ? "security" : "bucketSecurity");
    NexusFields advanced = config.section(config.has("advancedConnection") ? "advancedConnection" : "advancedBucketConnection");
    if (security.has("role") || security.has("sessionToken") || config.has("failoverBuckets")
        || !config.section("encryption").text("encryptionType", "none").equalsIgnoreCase("none")
        || config.flag("preSignedUrlEnabled", false)) {
      throw invalid("S3 credential, encryption or failover settings");
    }
    String endpoint = advanced.text("endpoint", "https://s3." + region + ".amazonaws.com");
    boolean explicit = security.has("accessKeyId") || security.has("secretAccessKey");
    // A GET deliberately excludes keys. Replaying it must not discard credentials on PUT.
    String source = explicit ? "static" : (update ? null : "default");
    return new BlobStoreRequest(name, "s3", null, endpoint, region, bucket.required("name"),
        bucket.text("prefix", ""), null, security.text("accessKeyId"), secret(security.text("secretAccessKey")),
        advanced.flag("forcePathStyle", false), null, null, null, source);
  }

  private static BlobStoreRequest azure(String name, NexusFields config) {
    NexusFields auth = config.section("authentication");
    String mode = switch (auth.text("authenticationMethod", auth.text("method", "ACCOUNTKEY"))) {
      case "ACCOUNTKEY" -> "account-key";
      case "MANAGEDIDENTITY" -> "managed-identity";
      case "ENVIRONMENTVARIABLE" -> "default";
      default -> throw invalid("authenticationMethod");
    };
    if (config.flag("preSignedUrlEnabled", false)) throw invalid("preSignedUrlEnabled");
    return new BlobStoreRequest(name, "azure", null, null, null, null, null, null, null, null,
        null, null, null, null, null, config.required("accountName"), config.required("containerName"),
        mode, secret(auth.text("accountKey")), null, null, null, null, null);
  }

  private static String secret(String value) {
    return "****".equals(value) ? null : value;
  }

  static Map<String, Object> configuration(BlobStoreView view, BlobStoreRecord record) {
    Map<String, Object> config = new LinkedHashMap<>();
    config.put("softQuota", quota(record));
    switch (view.type()) {
      case "file" -> config.put("path", view.path());
      case "s3" -> {
        config.put("name", view.name());
        config.put("type", "S3");
        var bucket = new LinkedHashMap<String, Object>();
        Map<String, Object> location = new LinkedHashMap<>();
        location.put("region", view.region());
        location.put("name", view.bucket());
        location.put("prefix", view.prefix());
        bucket.put("bucket", location);
        var advanced = new LinkedHashMap<String, Object>();
        if (view.endpoint() != null) advanced.put("endpoint", view.endpoint());
        advanced.put("forcePathStyle", view.pathStyleAccess());
        bucket.put("advancedConnection", advanced);
        config.put("bucketConfiguration", bucket);
      }
      case "azure" -> {
        config.put("name", view.name());
        String method = switch (view.credentialSource()) {
          case "account-key" -> "ACCOUNTKEY";
          case "managed-identity" -> "MANAGEDIDENTITY";
          case "default" -> "ENVIRONMENTVARIABLE";
          default -> throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED, "Unsupported Azure credentials");
        };
        config.put("bucketConfiguration", Map.of("accountName", view.accountName(), "containerName", view.bucket(),
            "authentication", Map.of("authenticationMethod", method)));
      }
      default -> throw invalid("type");
    }
    return config;
  }

  static Map<String, Object> quota(BlobStoreRecord record) {
    if (record.attributes() == null || !(record.attributes().get("softQuota") instanceof Map<?, ?> quota)) return null;
    return Map.of("type", quota.get("type"), "limit", quota.get("limit"));
  }

  static BlobStoreRecord withQuota(BlobStoreRecord record, Map<String, Object> quota) {
    if (quota == null) return record;
    NexusFields input = new NexusFields(quota);
    String type = input.required("type");
    if (!type.equals("spaceUsedQuota") && !(type.equals("spaceRemainingQuota") && record.type().equals("file"))) {
      throw invalid("softQuota.type");
    }
    long limit = input.number("limit");
    if (limit <= 0) throw invalid("softQuota.limit");
    var attributes = new LinkedHashMap<>(record.attributes());
    attributes.put("softQuota", Map.of("type", type, "limit", limit));
    return new BlobStoreRecord(record.id(), record.name(), record.type(), record.endpoint(), record.region(),
        record.bucket(), record.prefix(), attributes);
  }

  static Map<String, Object> requestQuota(NexusFields input) {
    if (!input.has("softQuota")) return null;
    NexusFields quota = input.section("softQuota");
    return Map.of("type", quota.required("type"), "limit", quota.number("limit"));
  }
}
