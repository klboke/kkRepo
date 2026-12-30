package com.github.klboke.kkrepo.server.repositories;

import com.fasterxml.jackson.databind.node.NullNode;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.catalog.NexusFields;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.ProxySettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryView;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** The list, summary and edit forms are distinct Nexus representations. */
record NexusRepositorySettings(RepositoryView view, NexusFields options, List<String> policies, boolean yumSigning) {
  boolean oci() {
    return options.flag("oci", false);
  }

  NexusRepositorySettings withPolicies(List<String> names) {
    return new NexusRepositorySettings(view, options, names, yumSigning);
  }

  static NexusRepositorySettings from(RepositoryView view, RepositoryRecord record) {
    Object saved = record.attributes() == null ? null : record.attributes().get("nexus");
    Map<?, ?> options = saved instanceof Map<?, ?> map ? map : Map.of();
    if (view.format() == RepositoryFormat.MAVEN2 && view.type() == RepositoryType.PROXY) {
      var maven = new LinkedHashMap<Object, Object>(options);
      if (record.versionPolicy() != null) maven.put("versionPolicy", record.versionPolicy());
      if (record.layoutPolicy() != null) maven.put("layoutPolicy", record.layoutPolicy());
      options = maven;
    }
    return new NexusRepositorySettings(view, new NexusFields(options), List.of(),
        record.attributes() != null && Boolean.TRUE.equals(record.attributes().get("yumSigningConfigured")));
  }

  Map<String, Object> summary(String origin) {
    Map<String, Object> row = common(view, origin);
    row.put("attributes", view.proxy() == null ? Map.of() :
        Map.of("proxy", Map.of("remoteUrl", view.proxy().remoteUrl())));
    return row;
  }

  private Map<String, Object> common(RepositoryView view, String origin) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("name", view.name());
    row.put("format", oci() ? "oci" : view.format().name().toLowerCase(Locale.ROOT));
    row.put("type", view.type().name().toLowerCase(Locale.ROOT));
    String path = view.url();
    row.put("url", origin + (path.endsWith("/") ? path.substring(0, path.length() - 1) : path));
    row.put("online", view.online());
    return row;
  }

  Map<String, Object> detail(String origin) {
    Map<String, Object> row = common(view, origin);
    Map<String, Object> storage = new LinkedHashMap<>();
    storage.put("blobStoreName", view.blobStoreName());
    storage.put("strictContentTypeValidation", view.strictContentTypeValidation());
    row.put("storage", storage);
    if (view.hosted() != null) {
      storage.put("writePolicy", view.hosted().writePolicy());
      // Keep the explicit JSON null even when the application's mapper omits null map entries.
      row.put("component", view.format() == RepositoryFormat.ANSIBLEGALAXY ? NullNode.getInstance()
          : Map.of("proprietaryComponents", options.flag("proprietaryComponents", false)));
    }
    if (view.group() != null) {
      Map<String, Object> group = new LinkedHashMap<>();
      group.put("memberNames", view.group().memberNames());
      if (view.group().writableMember() != null) group.put("writableMember", view.group().writableMember());
      row.put("group", group);
    } else {
      row.put("cleanup", policies.isEmpty() ? null : Map.of("policyNames", policies));
    }
    if (view.proxy() != null) {
      storage.put("writePolicy", "ALLOW");
      addProxy(row, view.proxy());
    }
    addFormat(row);
    return row;
  }

  private void addProxy(Map<String, Object> row, ProxySettings proxy) {
    var settings = new LinkedHashMap<String, Object>(Map.of("remoteUrl", proxy.remoteUrl(),
        "contentMaxAge", Objects.requireNonNullElse(proxy.contentMaxAgeMinutes(), 1440),
        "metadataMaxAge", Objects.requireNonNullElse(proxy.metadataMaxAgeMinutes(), 1440),
        "preserveEncodedCharacters", false));
    if (view.format() == RepositoryFormat.WINGET) {
      settings.put("respectUpstreamCacheControl", !Boolean.FALSE.equals(proxy.respectUpstreamCacheControl()));
    }
    row.put("proxy", settings);
    row.put("negativeCache", Map.of("enabled", options.flag("negativeCacheEnabled", true),
        "timeToLive", options.integer("negativeCacheTtl", 5, 0)));
    row.put("routingRuleName", view.routingRuleName());
    Map<String, Object> http = new LinkedHashMap<>();
    http.put("blocked", Boolean.TRUE.equals(proxy.blockOutboundConnections()));
    http.put("autoBlock", Boolean.TRUE.equals(proxy.autoBlock()));
    var connection = new LinkedHashMap<String, Object>();
    connection.put("enableCircularRedirects", false);
    connection.put("enableCookies", false);
    connection.put("useTrustStore", false);
    if (options.has("timeout")) connection.put("timeout", options.integer("timeout", 60, 1));
    if (options.has("retries")) connection.put("retries", 0);
    http.put("connection", connection);
    row.put("firewall", Map.of("mode", "DISABLED"));
    // RepositoryView has already removed the credentials. Never copy the stored proxy block.
    Map<String, String> auth = new LinkedHashMap<>();
    if (Boolean.TRUE.equals(proxy.remoteBearerTokenConfigured())) {
      auth.put("type", "bearerToken");
    } else if (proxy.remoteUsername() != null && !proxy.remoteUsername().isBlank()) {
      boolean ntlm = "ntlm".equals(proxy.remoteAuthenticationType());
      auth.put("type", ntlm ? "ntlm" : "username");
      auth.put("username", proxy.remoteUsername());
      if (ntlm) {
        auth.put("ntlmDomain", proxy.remoteNtlmDomain());
        auth.put("ntlmHost", proxy.remoteNtlmHost());
      }
    }
    http.put("authentication", auth.isEmpty() ? null : auth);
    row.put("httpClient", http);
  }

  private static Map<String, String> maskedSigning() {
    return Map.of("keypair", NexusRepositoryRequest.Signing.MASK);
  }

  private void addFormat(Map<String, Object> row) {
    if (view.format() == RepositoryFormat.MAVEN2 && view.type() != RepositoryType.GROUP) {
      row.put("maven", Map.of(
          "versionPolicy", view.hosted() == null ? options.text("versionPolicy", "RELEASE") : view.hosted().versionPolicy(),
          "layoutPolicy", view.hosted() == null ? options.text("layoutPolicy", "PERMISSIVE") : view.hosted().layoutPolicy(),
          "contentDisposition", options.text("contentDisposition", "ATTACHMENT")));
    }
    if (view.raw() != null) row.put("raw", Map.of("contentDisposition", view.raw().contentDisposition()));
    if (view.cargo() != null) row.put("cargo", Map.of("requireAuthentication", view.cargo().requireAuthentication()));
    if (view.apt() != null) {
      if (view.type() == RepositoryType.HOSTED) {
        row.put("apt", Map.of("distribution", view.apt().distribution()));
      } else {
        row.put("apt", Map.of("distribution", view.apt().distribution(), "flat", view.apt().flat(),
            "enforceDistribution", view.apt().enforceDistribution()));
      }
      if ("RESIGN".equals(view.apt().metadataMode())) row.put("aptSigning", maskedSigning());
    }
    if (view.alpine() != null && "RESIGN".equals(view.alpine().metadataMode())) {
      row.put("alpineSigning", maskedSigning());
    }
    if (view.format() == RepositoryFormat.YUM && yumSigning) row.put("yumSigning", maskedSigning());
    if (view.pypi() != null) row.put("pypi", Map.of("suffix", view.pypi().indexPath(), "removeQuarantinedVersions", false));
    if (view.yum() != null) {
      row.put("yum", Map.of("repodataDepth", view.yum().repodataDepth(), "deployPolicy", view.yum().deployPolicy()));
    }
    if (view.format() == RepositoryFormat.NPM && view.proxy() != null) {
      row.put("npm", Map.of("removeQuarantinedVersions", false));
    }
    if (view.format() == RepositoryFormat.CONAN && view.proxy() != null) {
      row.put("conanProxy", Map.of("conanVersion", "V2"));
    }
    if (view.format() == RepositoryFormat.SWIFT && view.proxy() != null) {
      row.put("swift", Map.of("requireAuthentication", false));
    }
    if (view.format() == RepositoryFormat.TERRAFORM && view.type() != RepositoryType.HOSTED) {
      row.put("terraform", Map.of("requireAuthentication", false));
    }
    if (view.format() == RepositoryFormat.NUGET && view.proxy() != null) {
      row.put("nugetProxy", Map.of("nugetVersion", options.text("nugetVersion", "V3"),
          "queryCacheItemMaxAge", options.integer("queryCacheItemMaxAge", 3600, -1)));
    }
    if (view.docker() != null) {
      var docker = new LinkedHashMap<String, Object>();
      docker.put("v1Enabled", false);
      docker.put("forceBasicAuth", options.flag("forceBasicAuth", true));
      docker.put("pathEnabled", options.has("pathEnabled") ? options.flag("pathEnabled", false) : null);
      docker.put("httpPort", view.docker().connectorPort());
      docker.put("httpsPort", view.docker().httpsConnectorPort());
      row.put(oci() ? "oci" : "docker", docker);
      if (oci()) row.put("cosign", Map.of("enforcement", "NONE"));
      if (view.proxy() != null) {
        var upstream = new LinkedHashMap<String, Object>();
        upstream.put("indexType", options.text("indexType", "REGISTRY"));
        if (options.has("indexUrl")) upstream.put("indexUrl", options.text("indexUrl"));
        upstream.put("cacheForeignLayers", false);
        upstream.put("foreignLayerUrlWhitelist", List.of());
        row.put(oci() ? "ociProxy" : "dockerProxy", upstream);
      }
    }
  }
}
