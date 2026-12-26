package com.github.klboke.kkrepo.persistence.jdbc.api.model;

import java.util.LinkedHashMap;
import java.util.Map;

public record BlobStoreRecord(
    Long id,
    String name,
    String type,
    String endpoint,
    String region,
    String bucket,
    String prefix,
    Map<String, Object> attributes) {

  /** Keep the original provider discriminator, including legacy aliases and rows without an engine. */
  public BlobStoreRecord withSettings(String endpoint, String region, String bucket, String prefix,
      Map<String, Object> settings) {
    var updated = new LinkedHashMap<>(settings);
    if (attributes != null && attributes.containsKey("engine")) {
      updated.put("engine", attributes.get("engine"));
    } else {
      updated.remove("engine");
    }
    return new BlobStoreRecord(id, name, type, endpoint, region, bucket, prefix, updated);
  }

  public String storedEngine() {
    Object engine = attributes == null ? null : attributes.get("engine");
    return engine == null ? "" : engine.toString();
  }

  public boolean hasSameBackend(BlobStoreRecord other) {
    return type.equals(other.type()) && storedEngine().equals(other.storedEngine());
  }
}
