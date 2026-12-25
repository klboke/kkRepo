package com.github.klboke.kkrepo.server.repositories;

import static com.github.klboke.kkrepo.server.repositories.RepositorySettingValues.blankToNull;
import static com.github.klboke.kkrepo.server.repositories.RepositorySettingValues.boolValue;
import static com.github.klboke.kkrepo.server.repositories.RepositorySettingValues.intValue;
import static com.github.klboke.kkrepo.server.repositories.RepositorySettingValues.stringList;
import static com.github.klboke.kkrepo.server.repositories.RepositorySettingValues.stringOrNull;
import static com.github.klboke.kkrepo.server.repositories.RepositorySettingValues.stringValue;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.ProxySettings;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryValidationException;
import com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxyConfig.Mode;
import com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxyConfig;
import com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxySettings;
import com.github.klboke.kkrepo.server.runtime.security.OutboundRequestPolicy;
import com.github.klboke.kkrepo.server.runtime.security.RedirectHosts;
import com.github.klboke.kkrepo.server.runtime.security.SecurityValidationException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** Validates proxy commands, merges partial updates and maps persisted proxy attributes. */
final class RepositoryProxyConfiguration {
  private static final int MAX_PROXY_REDIRECT_HOSTS = 64;

  private final OutboundRequestPolicy outboundPolicy;

  RepositoryProxyConfiguration(OutboundRequestPolicy outboundPolicy) {
    this.outboundPolicy = outboundPolicy;
  }

  /**
   * Settings for a repository that does not exist yet. Clients of the Nexus API cannot send an
   * outbound mode. When the administrator enabled the system proxy, such a repository must use it
   * and not connect to the internet directly. An explicit mode or repository proxy still wins.
   */
  ProxySettings requireNewProxy(ProxySettings settings, RepositoryFormat format,
      OutboundProxySettings outboundProxySettings) {
    String defaultRemote = defaultRemoteUrl(format);
    if (settings == null && defaultRemote != null) {
      settings = new ProxySettings(defaultRemote, null, null, null);
    }
    if (settings != null && settings.outboundProxyMode() == null
        && effectiveMode(settings) == Mode.DIRECT && outboundProxySettings != null) {
      OutboundProxyConfig system = outboundProxySettings.runtimeProxy();
      if (system != null && system.enabled()) {
        settings = withOutboundProxyMode(settings, Mode.INHERIT);
      }
    }
    return requireProxy(settings, format, outboundProxySettings);
  }

  ProxySettings requireProxy(ProxySettings settings, RepositoryFormat format,
      OutboundProxySettings outboundProxySettings) {
    String defaultRemote = defaultRemoteUrl(format);
    if (settings == null && defaultRemote != null) {
      settings = new ProxySettings(defaultRemote, null, null, null);
    }
    if (settings == null) {
      throw new RepositoryValidationException("proxy settings are required for proxy repositories");
    }
    if (defaultRemote != null
        && (settings.remoteUrl() == null || settings.remoteUrl().isBlank())) {
      settings = withRemoteUrl(settings, defaultRemote);
    }
    if (format == RepositoryFormat.SWIFT) {
      settings = withRemoteUrl(settings, normalizeSwiftRemoteUrl(settings.remoteUrl()));
    }
    if (format == RepositoryFormat.ANSIBLEGALAXY) {
      settings = withRemoteUrl(settings, normalizeAnsibleGalaxyRemoteUrl(settings.remoteUrl()));
    }
    settings = withAllowedRedirectHosts(
        settings, normalizeAllowedRedirectHosts(settings.allowedRedirectHosts()));
    validateProxy(settings, format, outboundProxySettings);
    return normalizeOutboundProxyType(settings);
  }

  /**
   * Rewrites a validated outbound proxy type to its canonical enum name (HTTP/SOCKS) so aliases
   * the validator accepts (e.g. "socks5", lowercase "http") round-trip through the admin UI,
   * whose select only offers the canonical values. Without this, loading an API-created alias
   * leaves the select blank and the next save clears the whole outbound proxy block.
   */
  private static ProxySettings normalizeOutboundProxyType(ProxySettings settings) {
    String raw = settings.outboundProxyType();
    if (raw == null || raw.isBlank()) {
      return settings;
    }
    com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxyConfig.Type type =
        com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxyConfig.parseType(raw);
    if (type == null || type.name().equals(raw)) {
      return settings;
    }
    return new ProxySettings(
        settings.remoteUrl(),
        settings.contentMaxAgeMinutes(),
        settings.metadataMaxAgeMinutes(),
        settings.autoBlock(),
        settings.remoteUsername(),
        settings.remotePassword(),
        settings.remotePasswordConfigured(),
        settings.remoteBearerToken(),
        settings.remoteBearerTokenConfigured(),
        type.name(),
        settings.outboundProxyHost(),
        settings.outboundProxyPort(),
        settings.outboundProxyUsername(),
        settings.outboundProxyPassword(),
        settings.outboundProxyPasswordConfigured(),
        settings.minimumReleaseAgeMinutes(),
        settings.allowedRedirectHosts(),
        settings.remoteAuthenticationType(), settings.remoteNtlmDomain(), settings.remoteNtlmHost(),
        settings.streamingEnabled(), settings.outboundProxyMode(), settings.blockOutboundConnections());
  }

  private static String defaultRemoteUrl(RepositoryFormat format) {
    return switch (format) {
      case PUB -> "https://pub.dev/";
      case COMPOSER -> "https://repo.packagist.org/";
      case TERRAFORM -> "https://registry.terraform.io/";
      case SWIFT -> "https://github.com/";
      case ANSIBLEGALAXY -> "https://galaxy.ansible.com/";
      case CONAN -> "https://center2.conan.io/";
      default -> null;
    };
  }

  /**
   * Rebuilds settings with a new remote URL while preserving every other field, including the
   * outbound network proxy. Using the compatibility constructor here previously dropped all
   * outbound proxy fields to null whenever a default remote was applied.
   */
  private static ProxySettings withRemoteUrl(ProxySettings settings, String remoteUrl) {
    return new ProxySettings(
        remoteUrl,
        settings.contentMaxAgeMinutes(),
        settings.metadataMaxAgeMinutes(),
        settings.autoBlock(),
        settings.remoteUsername(),
        settings.remotePassword(),
        settings.remotePasswordConfigured(),
        settings.remoteBearerToken(),
        settings.remoteBearerTokenConfigured(),
        settings.outboundProxyType(),
        settings.outboundProxyHost(),
        settings.outboundProxyPort(),
        settings.outboundProxyUsername(),
        settings.outboundProxyPassword(),
        settings.outboundProxyPasswordConfigured(),
        settings.minimumReleaseAgeMinutes(),
        settings.allowedRedirectHosts(),
        settings.remoteAuthenticationType(), settings.remoteNtlmDomain(), settings.remoteNtlmHost(),
        settings.streamingEnabled(), settings.outboundProxyMode(), settings.blockOutboundConnections());
  }

  private static ProxySettings withOutboundProxyMode(ProxySettings settings, Mode mode) {
    return new ProxySettings(
        settings.remoteUrl(),
        settings.contentMaxAgeMinutes(),
        settings.metadataMaxAgeMinutes(),
        settings.autoBlock(),
        settings.remoteUsername(),
        settings.remotePassword(),
        settings.remotePasswordConfigured(),
        settings.remoteBearerToken(),
        settings.remoteBearerTokenConfigured(),
        settings.outboundProxyType(),
        settings.outboundProxyHost(),
        settings.outboundProxyPort(),
        settings.outboundProxyUsername(),
        settings.outboundProxyPassword(),
        settings.outboundProxyPasswordConfigured(),
        settings.minimumReleaseAgeMinutes(),
        settings.allowedRedirectHosts(),
        settings.remoteAuthenticationType(), settings.remoteNtlmDomain(), settings.remoteNtlmHost(),
        settings.streamingEnabled(), mode, settings.blockOutboundConnections());
  }

  private static ProxySettings withAllowedRedirectHosts(
      ProxySettings settings, List<String> allowedRedirectHosts) {
    return new ProxySettings(
        settings.remoteUrl(),
        settings.contentMaxAgeMinutes(),
        settings.metadataMaxAgeMinutes(),
        settings.autoBlock(),
        settings.remoteUsername(),
        settings.remotePassword(),
        settings.remotePasswordConfigured(),
        settings.remoteBearerToken(),
        settings.remoteBearerTokenConfigured(),
        settings.outboundProxyType(),
        settings.outboundProxyHost(),
        settings.outboundProxyPort(),
        settings.outboundProxyUsername(),
        settings.outboundProxyPassword(),
        settings.outboundProxyPasswordConfigured(),
        settings.minimumReleaseAgeMinutes(),
        allowedRedirectHosts,
        settings.remoteAuthenticationType(), settings.remoteNtlmDomain(), settings.remoteNtlmHost(),
        settings.streamingEnabled(), settings.outboundProxyMode(), settings.blockOutboundConnections());
  }

  private void validateProxy(ProxySettings settings, RepositoryFormat format,
      OutboundProxySettings outboundProxySettings) {
    if (settings.remoteUrl() == null || settings.remoteUrl().isBlank()) {
      throw new RepositoryValidationException("proxy.remoteUrl is required");
    }
    boolean blockOutbound = Boolean.TRUE.equals(settings.blockOutboundConnections());
    if (settings.remotePassword() != null && !settings.remotePassword().isBlank()
        && (settings.remoteUsername() == null || settings.remoteUsername().isBlank())) {
      throw new RepositoryValidationException("proxy.remoteUsername is required when proxy.remotePassword is set");
    }
    String authType = settings.remoteAuthenticationType();
    if (authType != null && !authType.isBlank() && !"auto".equals(authType) && !"ntlm".equals(authType)) {
      throw new RepositoryValidationException("proxy.remoteAuthenticationType must be auto or ntlm");
    }
    if ("ntlm".equals(authType)) {
      if (format != RepositoryFormat.NUGET) {
        throw new RepositoryValidationException("NTLM upstream authentication is currently supported for NuGet proxy repositories");
      }
      if (settings.remoteUsername() == null || settings.remoteUsername().isBlank()
          || settings.remotePassword() == null || settings.remotePassword().isBlank()) {
        throw new RepositoryValidationException("NTLM requires proxy.remoteUsername and proxy.remotePassword");
      }
      if (settings.remoteBearerToken() != null && !settings.remoteBearerToken().isBlank()) {
        throw new RepositoryValidationException("Clear proxy.remoteBearerToken before selecting NTLM authentication");
      }
    }
    OutboundProxyConfig storedProxy = validateOutboundProxy(settings);
    Mode mode = effectiveMode(settings);
    if (mode == Mode.OVERRIDE && storedProxy == null) {
      throw new RepositoryValidationException("Configure a repository proxy host and port before using it");
    }
    OutboundProxyConfig outboundProxy = switch (mode) {
      case DIRECT -> null;
      case INHERIT -> outboundProxySettings.runtimeProxy();
      case OVERRIDE -> storedProxy;
    };
    try {
      // A blocked upstream may already be unavailable. Validate the URI here and resolve its
      // addresses when unblocking or before a later outbound request.
      outboundPolicy.validateHttpUri(settings.remoteUrl(), "proxy.remoteUrl",
          blockOutbound || OutboundProxyConfig.forTarget(outboundProxy, settings.remoteUrl()) != null);
    } catch (SecurityValidationException e) {
      throw new RepositoryValidationException(e.getMessage());
    }
    if (normalizeAllowedRedirectHosts(settings.allowedRedirectHosts()).contains("*")) {
      if (!"https".equalsIgnoreCase(java.net.URI.create(settings.remoteUrl()).getScheme())) {
        throw new RepositoryValidationException("Standalone * requires an HTTPS upstream");
      }
      if (mode != Mode.DIRECT) {
        throw new RepositoryValidationException("Standalone * requires direct outbound transport");
      }
    }
    int minimumReleaseAge = settings.minimumReleaseAgeMinutes() == null
        ? 0
        : settings.minimumReleaseAgeMinutes();
    if (minimumReleaseAge < 0) {
      throw new RepositoryValidationException("proxy.minimumReleaseAgeMinutes must be at least 0");
    }
    if (minimumReleaseAge > 0 && !RepositoryRuntime.supportsMinimumReleaseAge(format)) {
      throw new RepositoryValidationException(
          "proxy.minimumReleaseAgeMinutes is only supported for npm, Go, Maven and PyPI proxy repositories");
    }
    if (format == RepositoryFormat.SWIFT) {
      normalizeSwiftRemoteUrl(settings.remoteUrl());
    }
  }

  private static List<String> normalizeAllowedRedirectHosts(List<String> hosts) {
    if (hosts == null || hosts.isEmpty()) return List.of();
    LinkedHashSet<String> normalized = new LinkedHashSet<>();
    for (String host : hosts) {
      try {
        normalized.add(RedirectHosts.normalizeRule(host));
      } catch (IllegalArgumentException e) {
        throw invalidRedirectHost();
      }
      if (normalized.size() > MAX_PROXY_REDIRECT_HOSTS) {
        throw new RepositoryValidationException(
            "proxy.allowedRedirectHosts supports at most " + MAX_PROXY_REDIRECT_HOSTS + " hosts");
      }
    }
    return List.copyOf(normalized);
  }

  private static RepositoryValidationException invalidRedirectHost() {
    return new RepositoryValidationException(
        "proxy.allowedRedirectHosts entries must be standalone *, exact host names or *.example.com patterns without a scheme, port, or path");
  }

  static Mode effectiveMode(ProxySettings settings) {
    if (settings == null) return Mode.DIRECT;
    if (settings.outboundProxyMode() != null) return settings.outboundProxyMode();
    return settings.outboundProxyHost() != null && !settings.outboundProxyHost().isBlank()
        && settings.outboundProxyPort() != null && settings.outboundProxyPort() > 0
        && settings.outboundProxyPort() <= 65535 ? Mode.OVERRIDE : Mode.DIRECT;
  }

  private OutboundProxyConfig validateOutboundProxy(ProxySettings settings) {
    boolean hasType = settings.outboundProxyType() != null && !settings.outboundProxyType().isBlank();
    boolean hasHost = settings.outboundProxyHost() != null && !settings.outboundProxyHost().isBlank();
    Integer port = settings.outboundProxyPort();
    if (!hasType && !hasHost && port == null
        && (settings.outboundProxyUsername() == null || settings.outboundProxyUsername().isBlank())
        && (settings.outboundProxyPassword() == null || settings.outboundProxyPassword().isBlank())) {
      return null;
    }
    if (!hasHost) {
      throw new RepositoryValidationException("proxy.outboundProxyHost is required when an outbound proxy is configured");
    }
    if (port == null || port < 1 || port > 65535) {
      throw new RepositoryValidationException("proxy.outboundProxyPort must be between 1 and 65535");
    }
    OutboundProxyConfig.Type type = OutboundProxyConfig.parseType(settings.outboundProxyType());
    if (type == null) {
      throw new RepositoryValidationException(
          "proxy.outboundProxyType must be HTTP or SOCKS (was: " + settings.outboundProxyType() + ")");
    }
    if ((settings.outboundProxyPassword() != null && !settings.outboundProxyPassword().isBlank())
        && (settings.outboundProxyUsername() == null || settings.outboundProxyUsername().isBlank())) {
      throw new RepositoryValidationException(
          "proxy.outboundProxyUsername is required when proxy.outboundProxyPassword is set");
    }
    return new OutboundProxyConfig(
        type,
        settings.outboundProxyHost(),
        port,
        settings.outboundProxyUsername(),
        settings.outboundProxyPassword());
  }

  private static String normalizeSwiftRemoteUrl(String remoteUrl) {
    String candidate = remoteUrl == null || remoteUrl.isBlank() ? "https://github.com/" : remoteUrl.trim();
    try {
      URI uri = new URI(candidate);
      String path = uri.getPath();
      boolean githubRoot = "https".equalsIgnoreCase(uri.getScheme())
          && "github.com".equalsIgnoreCase(uri.getHost())
          && (uri.getPort() == -1 || uri.getPort() == 443)
          && uri.getUserInfo() == null
          && uri.getQuery() == null
          && uri.getFragment() == null
          && (path == null || path.isBlank() || "/".equals(path));
      if (!githubRoot) {
        throw new RepositoryValidationException(
            "Swift proxy.remoteUrl must be the GitHub base URL https://github.com/");
      }
      return "https://github.com/";
    } catch (URISyntaxException e) {
      throw new RepositoryValidationException(
          "Swift proxy.remoteUrl must be the GitHub base URL https://github.com/");
    }
  }

  static ProxySettings mergeProxy(ProxySettings existing, String existingRemoteUrl, ProxySettings incoming) {
    if (incoming == null) {
      return existing == null
          ? new ProxySettings(existingRemoteUrl, null, null, null)
          : existing;
    }
    ProxySettings base = existing == null
        ? new ProxySettings(existingRemoteUrl, null, null, null)
        : existing;

    // Mode-only changes preserve the dormant override. Legacy callers can still clear or
    // replace the whole block through outboundProxyType without sending a mode.
    Mode mode = incoming.outboundProxyMode() != null ? incoming.outboundProxyMode()
        : incoming.outboundProxyType() == null ? base.outboundProxyMode() : null;
    String mergedOutboundProxyType;
    String mergedOutboundProxyHost;
    Integer mergedOutboundProxyPort;
    String mergedOutboundProxyUsername;
    String mergedOutboundProxyPassword;
    if (incoming.outboundProxyType() == null
        || (incoming.outboundProxyMode() != null && mode != Mode.OVERRIDE)) {
      mergedOutboundProxyType = base.outboundProxyType();
      mergedOutboundProxyHost = base.outboundProxyHost();
      mergedOutboundProxyPort = base.outboundProxyPort();
      mergedOutboundProxyUsername = base.outboundProxyUsername();
      mergedOutboundProxyPassword = base.outboundProxyPassword();
    } else if (incoming.outboundProxyType().isBlank()) {
      mergedOutboundProxyType = null;
      mergedOutboundProxyHost = null;
      mergedOutboundProxyPort = null;
      mergedOutboundProxyUsername = null;
      mergedOutboundProxyPassword = null;
    } else {
      mergedOutboundProxyType = incoming.outboundProxyType();
      mergedOutboundProxyHost = blankToNull(incoming.outboundProxyHost());
      mergedOutboundProxyPort = incoming.outboundProxyPort();
      mergedOutboundProxyUsername = blankToNull(incoming.outboundProxyUsername());
      mergedOutboundProxyPassword = mergedOutboundProxyPassword(base, incoming);
    }

    return new ProxySettings(
        incoming.remoteUrl() == null ? base.remoteUrl() : incoming.remoteUrl(),
        incoming.contentMaxAgeMinutes() == null ? base.contentMaxAgeMinutes() : incoming.contentMaxAgeMinutes(),
        incoming.metadataMaxAgeMinutes() == null ? base.metadataMaxAgeMinutes() : incoming.metadataMaxAgeMinutes(),
        incoming.autoBlock() == null ? base.autoBlock() : incoming.autoBlock(),
        incoming.remoteUsername() == null ? base.remoteUsername() : blankToNull(incoming.remoteUsername()),
        mergedProxyPassword(base, incoming),
        null,
        mergedProxyBearerToken(base, incoming),
        null,
        mergedOutboundProxyType,
        mergedOutboundProxyHost,
        mergedOutboundProxyPort,
        mergedOutboundProxyUsername,
        mergedOutboundProxyPassword,
        null,
        incoming.minimumReleaseAgeMinutes() == null
            ? base.minimumReleaseAgeMinutes()
            : incoming.minimumReleaseAgeMinutes(),
        incoming.allowedRedirectHosts() == null
            ? base.allowedRedirectHosts()
            : incoming.allowedRedirectHosts(),
        incoming.remoteAuthenticationType() == null ? base.remoteAuthenticationType() : incoming.remoteAuthenticationType(),
        incoming.remoteNtlmDomain() == null ? base.remoteNtlmDomain() : blankToNull(incoming.remoteNtlmDomain()),
        incoming.remoteNtlmHost() == null ? base.remoteNtlmHost() : blankToNull(incoming.remoteNtlmHost()),
        incoming.streamingEnabled() == null ? base.streamingEnabled() : incoming.streamingEnabled(), mode,
        incoming.blockOutboundConnections() == null
            ? base.blockOutboundConnections() : incoming.blockOutboundConnections());
  }

  private static String mergedOutboundProxyPassword(ProxySettings base, ProxySettings incoming) {
    if (incoming.outboundProxyPassword() != null && !incoming.outboundProxyPassword().isBlank()) {
      return incoming.outboundProxyPassword();
    }
    if (Boolean.FALSE.equals(incoming.outboundProxyPasswordConfigured())) {
      return null;
    }
    return base.outboundProxyPassword();
  }

  private static String mergedProxyPassword(ProxySettings base, ProxySettings incoming) {
    if (incoming.remotePassword() != null && !incoming.remotePassword().isBlank()) {
      return incoming.remotePassword();
    }
    if (Boolean.FALSE.equals(incoming.remotePasswordConfigured())) {
      return null;
    }
    return base.remotePassword();
  }

  private static String mergedProxyBearerToken(ProxySettings base, ProxySettings incoming) {
    if (incoming.remoteBearerToken() != null && !incoming.remoteBearerToken().isBlank()) {
      return incoming.remoteBearerToken();
    }
    if (Boolean.FALSE.equals(incoming.remoteBearerTokenConfigured())) {
      return null;
    }
    return base.remoteBearerToken();
  }

  static Map<String, Object> proxyAttributes(ProxySettings proxy) {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("remoteUrl", proxy.remoteUrl());
    map.put("streamingEnabled", Boolean.TRUE.equals(proxy.streamingEnabled()));
    if (proxy.contentMaxAgeMinutes() != null) map.put("contentMaxAgeMinutes", proxy.contentMaxAgeMinutes());
    if (proxy.metadataMaxAgeMinutes() != null) map.put("metadataMaxAgeMinutes", proxy.metadataMaxAgeMinutes());
    if (proxy.minimumReleaseAgeMinutes() != null) {
      map.put("minimumReleaseAgeMinutes", proxy.minimumReleaseAgeMinutes());
    }
    if (proxy.allowedRedirectHosts() != null && !proxy.allowedRedirectHosts().isEmpty()) {
      map.put("allowedRedirectHosts", List.copyOf(proxy.allowedRedirectHosts()));
    }
    if (proxy.remoteAuthenticationType() != null) map.put("remoteAuthenticationType", proxy.remoteAuthenticationType());
    if (proxy.remoteNtlmDomain() != null) map.put("remoteNtlmDomain", proxy.remoteNtlmDomain());
    if (proxy.remoteNtlmHost() != null) map.put("remoteNtlmHost", proxy.remoteNtlmHost());
    if (proxy.autoBlock() != null) map.put("autoBlock", proxy.autoBlock());
    if (proxy.blockOutboundConnections() != null) {
      map.put("blockOutboundConnections", proxy.blockOutboundConnections());
    }
    if (proxy.remoteUsername() != null && !proxy.remoteUsername().isBlank()) {
      map.put("remoteUsername", proxy.remoteUsername());
    }
    if (proxy.remotePassword() != null && !proxy.remotePassword().isBlank()) {
      map.put("remotePassword", proxy.remotePassword());
    }
    if (proxy.remoteBearerToken() != null && !proxy.remoteBearerToken().isBlank()) {
      map.put("remoteBearerToken", proxy.remoteBearerToken());
    }
    if (proxy.outboundProxyMode() != null) {
      map.put("outboundProxyMode", proxy.outboundProxyMode().name());
    }
    if (proxy.outboundProxyType() != null && !proxy.outboundProxyType().isBlank()) {
      map.put("outboundProxyType", proxy.outboundProxyType());
    }
    if (proxy.outboundProxyHost() != null && !proxy.outboundProxyHost().isBlank()) {
      map.put("outboundProxyHost", proxy.outboundProxyHost());
    }
    if (proxy.outboundProxyPort() != null) {
      map.put("outboundProxyPort", proxy.outboundProxyPort());
    }
    if (proxy.outboundProxyUsername() != null && !proxy.outboundProxyUsername().isBlank()) {
      map.put("outboundProxyUsername", proxy.outboundProxyUsername());
    }
    if (proxy.outboundProxyPassword() != null && !proxy.outboundProxyPassword().isBlank()) {
      map.put("outboundProxyPassword", proxy.outboundProxyPassword());
    }
    return map;
  }

  static ProxySettings readProxyAttributes(RepositoryRecord record) {
    Map<String, Object> attrs = record.attributes();
    Object raw = attrs == null ? null : attrs.get("proxy");
    if (!(raw instanceof Map<?, ?> proxyMap)) {
      return new ProxySettings(record.proxyRemoteUrl(), null, null, null);
    }
    return new ProxySettings(
        stringValue(proxyMap.get("remoteUrl"), record.proxyRemoteUrl()),
        intValue(proxyMap.get("contentMaxAgeMinutes")),
        intValue(proxyMap.get("metadataMaxAgeMinutes")),
        boolValue(proxyMap.get("autoBlock")),
        blankToNull(proxyMap.get("remoteUsername") == null ? null : proxyMap.get("remoteUsername").toString()),
        blankToNull(proxyMap.get("remotePassword") == null ? null : proxyMap.get("remotePassword").toString()),
        null,
        blankToNull(proxyMap.get("remoteBearerToken") == null ? null : proxyMap.get("remoteBearerToken").toString()),
        null,
        stringOrNull(proxyMap.get("outboundProxyType")),
        blankToNull(stringOrNull(proxyMap.get("outboundProxyHost"))),
        intValue(proxyMap.get("outboundProxyPort")),
        blankToNull(stringOrNull(proxyMap.get("outboundProxyUsername"))),
        blankToNull(stringOrNull(proxyMap.get("outboundProxyPassword"))),
        null,
        intValue(proxyMap.get("minimumReleaseAgeMinutes")),
        stringList(proxyMap.get("allowedRedirectHosts")),
        stringOrNull(proxyMap.get("remoteAuthenticationType")),
        stringOrNull(proxyMap.get("remoteNtlmDomain")),
        stringOrNull(proxyMap.get("remoteNtlmHost")),
        boolValue(proxyMap.get("streamingEnabled")),
        proxyMap.get("outboundProxyMode") == null ? null
            : Mode.valueOf(proxyMap.get("outboundProxyMode").toString()),
        boolValue(proxyMap.get("blockOutboundConnections")));
  }

  static ProxySettings readProxyAttributesOrDefaults(RepositoryRecord record) {
    ProxySettings parsed = readProxyAttributes(record);
    ProxySettings effective = parsed == null
        ? new ProxySettings(record.proxyRemoteUrl(), null, null, null)
        : parsed;
    String outboundPassword = effective.outboundProxyPassword();
    return new ProxySettings(
        effective.remoteUrl(),
        effective.contentMaxAgeMinutes(),
        effective.metadataMaxAgeMinutes(),
        effective.autoBlock(),
        effective.remoteUsername(),
        null,
        effective.remotePassword() != null && !effective.remotePassword().isBlank(),
        null,
        effective.remoteBearerToken() != null && !effective.remoteBearerToken().isBlank(),
        effective.outboundProxyType(),
        effective.outboundProxyHost(),
        effective.outboundProxyPort(),
        effective.outboundProxyUsername(),
        null,
        outboundPassword != null && !outboundPassword.isBlank(),
        effective.minimumReleaseAgeMinutes() == null ? 0 : effective.minimumReleaseAgeMinutes(),
        effective.allowedRedirectHosts() == null ? List.of() : effective.allowedRedirectHosts(),
        effective.remoteAuthenticationType(), effective.remoteNtlmDomain(), effective.remoteNtlmHost(),
        Boolean.TRUE.equals(effective.streamingEnabled()), effectiveMode(effective),
        Boolean.TRUE.equals(effective.blockOutboundConnections()));
  }

  private static String normalizeAnsibleGalaxyRemoteUrl(String remoteUrl) {
    String normalized = remoteUrl == null ? null : remoteUrl.trim();
    if (normalized == null || normalized.isEmpty() || normalized.endsWith("/")) {
      return normalized;
    }
    return normalized + "/";
  }
}
