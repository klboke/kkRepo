package com.github.klboke.kkrepo.server.catalog;

import com.github.klboke.kkrepo.core.RepositoryAttributes.ConanOverrides;
import com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxyConfig.Mode;

import java.util.List;

/**
 * Repository creation and update requests. The read model reuses the settings records.
 */
public final class RepositoryCommands {
  private RepositoryCommands() {
  }

  public record CreateCommand(
      String name,
      String recipe,
      Boolean online,
      String blobStoreName,
      Boolean strictContentTypeValidation,
      HostedSettings hosted,
      ProxySettings proxy,
      RawSettings raw,
      DockerSettings docker,
      CargoSettings cargo,
      GroupSettings group,
      AptSettings apt,
      AlpineSettings alpine,
      PypiSettings pypi,
      YumSettings yum,
      ConanOverrides conan,
      @com.fasterxml.jackson.annotation.JsonAlias("routingRule") String routingRuleName) {
    /** Compatibility constructor for repository clients without routing rules. */
    public CreateCommand(
        String name,
        String recipe,
        Boolean online,
        String blobStoreName,
        Boolean strictContentTypeValidation,
        HostedSettings hosted,
        ProxySettings proxy,
        RawSettings raw,
        DockerSettings docker,
        CargoSettings cargo,
        GroupSettings group,
        AptSettings apt,
        AlpineSettings alpine,
        PypiSettings pypi,
        YumSettings yum,
        ConanOverrides conan) {
      this(name, recipe, online, blobStoreName, strictContentTypeValidation, hosted, proxy, raw,
          docker, cargo, group, apt, alpine, pypi, yum, conan, null);
    }

    /** Compatibility constructor for callers without Conan manifest overrides. */
    public CreateCommand(
        String name,
        String recipe,
        Boolean online,
        String blobStoreName,
        Boolean strictContentTypeValidation,
        HostedSettings hosted,
        ProxySettings proxy,
        RawSettings raw,
        DockerSettings docker,
        CargoSettings cargo,
        GroupSettings group,
        AptSettings apt,
        AlpineSettings alpine,
        PypiSettings pypi,
        YumSettings yum) {
      this(name, recipe, online, blobStoreName, strictContentTypeValidation, hosted, proxy, raw, docker,
          cargo, group, apt, alpine, pypi, yum, null);
    }

    /** Compatibility constructor for callers that predate Yum repodata-depth settings. */
    public CreateCommand(
        String name,
        String recipe,
        Boolean online,
        String blobStoreName,
        Boolean strictContentTypeValidation,
        HostedSettings hosted,
        ProxySettings proxy,
        RawSettings raw,
        DockerSettings docker,
        CargoSettings cargo,
        GroupSettings group,
        AptSettings apt,
        AlpineSettings alpine,
        PypiSettings pypi) {
      this(name, recipe, online, blobStoreName, strictContentTypeValidation, hosted, proxy, raw, docker,
          cargo, group, apt, alpine, pypi, null);
    }

    public CreateCommand(
        String name,
        String recipe,
        Boolean online,
        String blobStoreName,
        Boolean strictContentTypeValidation,
        HostedSettings hosted,
        ProxySettings proxy,
        RawSettings raw,
        DockerSettings docker,
        CargoSettings cargo,
        GroupSettings group) {
      this(name, recipe, online, blobStoreName, strictContentTypeValidation, hosted, proxy,
          raw, docker, cargo, group, null, null, null);
    }

    public CreateCommand(
        String name,
        String recipe,
        Boolean online,
        String blobStoreName,
        Boolean strictContentTypeValidation,
        HostedSettings hosted,
        ProxySettings proxy,
        RawSettings raw,
        DockerSettings docker,
        CargoSettings cargo,
        GroupSettings group,
        AptSettings apt) {
      this(name, recipe, online, blobStoreName, strictContentTypeValidation, hosted, proxy,
          raw, docker, cargo, group, apt, null, null);
    }

    /** Compatibility constructor for callers that predate PyPI proxy index-path settings. */
    public CreateCommand(
        String name,
        String recipe,
        Boolean online,
        String blobStoreName,
        Boolean strictContentTypeValidation,
        HostedSettings hosted,
        ProxySettings proxy,
        RawSettings raw,
        DockerSettings docker,
        CargoSettings cargo,
        GroupSettings group,
        AptSettings apt,
        AlpineSettings alpine) {
      this(name, recipe, online, blobStoreName, strictContentTypeValidation, hosted, proxy,
          raw, docker, cargo, group, apt, alpine, null);
    }
  }

  public record UpdateCommand(
      Boolean online,
      String blobStoreName,
      Boolean strictContentTypeValidation,
      HostedSettings hosted,
      ProxySettings proxy,
      RawSettings raw,
      DockerSettings docker,
      CargoSettings cargo,
      GroupSettings group,
      AptSettings apt,
      AlpineSettings alpine,
      PypiSettings pypi,
      YumSettings yum,
      ConanOverrides conan,
      @com.fasterxml.jackson.annotation.JsonAlias("routingRule") String routingRuleName) {
    /** Compatibility constructor for repository clients without routing rules. */
    public UpdateCommand(
        Boolean online,
        String blobStoreName,
        Boolean strictContentTypeValidation,
        HostedSettings hosted,
        ProxySettings proxy,
        RawSettings raw,
        DockerSettings docker,
        CargoSettings cargo,
        GroupSettings group,
        AptSettings apt,
        AlpineSettings alpine,
        PypiSettings pypi,
        YumSettings yum,
        ConanOverrides conan) {
      this(online, blobStoreName, strictContentTypeValidation, hosted, proxy, raw,
          docker, cargo, group, apt, alpine, pypi, yum, conan, null);
    }

    /** Compatibility constructor for callers without Conan manifest overrides. */
    public UpdateCommand(
        Boolean online,
        String blobStoreName,
        Boolean strictContentTypeValidation,
        HostedSettings hosted,
        ProxySettings proxy,
        RawSettings raw,
        DockerSettings docker,
        CargoSettings cargo,
        GroupSettings group,
        AptSettings apt,
        AlpineSettings alpine,
        PypiSettings pypi,
        YumSettings yum) {
      this(online, blobStoreName, strictContentTypeValidation, hosted, proxy, raw, docker, cargo, group,
          apt, alpine, pypi, yum, null);
    }

    /** Compatibility constructor for callers that predate Yum repodata-depth settings. */
    public UpdateCommand(
        Boolean online,
        String blobStoreName,
        Boolean strictContentTypeValidation,
        HostedSettings hosted,
        ProxySettings proxy,
        RawSettings raw,
        DockerSettings docker,
        CargoSettings cargo,
        GroupSettings group,
        AptSettings apt,
        AlpineSettings alpine,
        PypiSettings pypi) {
      this(online, blobStoreName, strictContentTypeValidation, hosted, proxy, raw, docker, cargo, group,
          apt, alpine, pypi, null);
    }

    public UpdateCommand(
        Boolean online,
        String blobStoreName,
        Boolean strictContentTypeValidation,
        HostedSettings hosted,
        ProxySettings proxy,
        RawSettings raw,
        DockerSettings docker,
        CargoSettings cargo,
        GroupSettings group) {
      this(online, blobStoreName, strictContentTypeValidation, hosted, proxy, raw, docker,
          cargo, group, null, null, null);
    }

    public UpdateCommand(
        Boolean online,
        String blobStoreName,
        Boolean strictContentTypeValidation,
        HostedSettings hosted,
        ProxySettings proxy,
        RawSettings raw,
        DockerSettings docker,
        CargoSettings cargo,
        GroupSettings group,
        AptSettings apt) {
      this(online, blobStoreName, strictContentTypeValidation, hosted, proxy, raw, docker,
          cargo, group, apt, null, null);
    }

    /** Compatibility constructor for callers that predate PyPI proxy index-path settings. */
    public UpdateCommand(
        Boolean online,
        String blobStoreName,
        Boolean strictContentTypeValidation,
        HostedSettings hosted,
        ProxySettings proxy,
        RawSettings raw,
        DockerSettings docker,
        CargoSettings cargo,
        GroupSettings group,
        AptSettings apt,
        AlpineSettings alpine) {
      this(online, blobStoreName, strictContentTypeValidation, hosted, proxy, raw, docker,
          cargo, group, apt, alpine, null);
    }
  }

  public record HostedSettings(
      String writePolicy,
      String versionPolicy,
      String layoutPolicy) {
  }

  public record OutboundProxyCommand(
      Mode mode, String type, String host, Integer port, String username, String password,
      boolean clearPassword, Mode expectedMode) {}

  public record ProxySettings(
      String remoteUrl,
      Integer contentMaxAgeMinutes,
      Integer metadataMaxAgeMinutes,
      Boolean autoBlock,
      String remoteUsername,
      String remotePassword,
      Boolean remotePasswordConfigured,
      String remoteBearerToken,
      Boolean remoteBearerTokenConfigured,
      String outboundProxyType,
      String outboundProxyHost,
      Integer outboundProxyPort,
      String outboundProxyUsername,
      String outboundProxyPassword,
      Boolean outboundProxyPasswordConfigured,
      Integer minimumReleaseAgeMinutes,
      List<String> allowedRedirectHosts,
      String remoteAuthenticationType,
      String remoteNtlmDomain,
      String remoteNtlmHost,
      Boolean streamingEnabled,
      Mode outboundProxyMode,
      Boolean blockOutboundConnections,
      Boolean respectUpstreamCacheControl) {
    public ProxySettings(
      String remoteUrl,
      Integer contentMaxAgeMinutes,
      Integer metadataMaxAgeMinutes,
      Boolean autoBlock,
      String remoteUsername,
      String remotePassword,
      Boolean remotePasswordConfigured,
      String remoteBearerToken,
      Boolean remoteBearerTokenConfigured,
      String outboundProxyType,
      String outboundProxyHost,
      Integer outboundProxyPort,
      String outboundProxyUsername,
      String outboundProxyPassword,
      Boolean outboundProxyPasswordConfigured,
      Integer minimumReleaseAgeMinutes,
      List<String> allowedRedirectHosts,
      String remoteAuthenticationType,
      String remoteNtlmDomain,
      String remoteNtlmHost,
      Boolean streamingEnabled,
      Mode outboundProxyMode,
      Boolean blockOutboundConnections) {
      this(remoteUrl, contentMaxAgeMinutes, metadataMaxAgeMinutes, autoBlock, remoteUsername,
          remotePassword, remotePasswordConfigured, remoteBearerToken, remoteBearerTokenConfigured,
          outboundProxyType, outboundProxyHost, outboundProxyPort, outboundProxyUsername,
          outboundProxyPassword, outboundProxyPasswordConfigured, minimumReleaseAgeMinutes,
          allowedRedirectHosts, remoteAuthenticationType, remoteNtlmDomain, remoteNtlmHost,
          streamingEnabled, outboundProxyMode, blockOutboundConnections, null);
    }

    public ProxySettings(
      String remoteUrl,
      Integer contentMaxAgeMinutes,
      Integer metadataMaxAgeMinutes,
      Boolean autoBlock,
      String remoteUsername,
      String remotePassword,
      Boolean remotePasswordConfigured,
      String remoteBearerToken,
      Boolean remoteBearerTokenConfigured,
      String outboundProxyType,
      String outboundProxyHost,
      Integer outboundProxyPort,
      String outboundProxyUsername,
      String outboundProxyPassword,
      Boolean outboundProxyPasswordConfigured,
      Integer minimumReleaseAgeMinutes,
      List<String> allowedRedirectHosts,
      String remoteAuthenticationType,
      String remoteNtlmDomain,
      String remoteNtlmHost,
      Boolean streamingEnabled,
      Mode outboundProxyMode) {
      this(remoteUrl, contentMaxAgeMinutes, metadataMaxAgeMinutes, autoBlock, remoteUsername,
          remotePassword, remotePasswordConfigured, remoteBearerToken, remoteBearerTokenConfigured,
          outboundProxyType, outboundProxyHost, outboundProxyPort, outboundProxyUsername,
          outboundProxyPassword, outboundProxyPasswordConfigured, minimumReleaseAgeMinutes,
          allowedRedirectHosts, remoteAuthenticationType, remoteNtlmDomain, remoteNtlmHost,
          streamingEnabled, outboundProxyMode, null);
    }

    public ProxySettings(
      String remoteUrl,
      Integer contentMaxAgeMinutes,
      Integer metadataMaxAgeMinutes,
      Boolean autoBlock,
      String remoteUsername,
      String remotePassword,
      Boolean remotePasswordConfigured,
      String remoteBearerToken,
      Boolean remoteBearerTokenConfigured,
      String outboundProxyType,
      String outboundProxyHost,
      Integer outboundProxyPort,
      String outboundProxyUsername,
      String outboundProxyPassword,
      Boolean outboundProxyPasswordConfigured,
      Integer minimumReleaseAgeMinutes,
      List<String> allowedRedirectHosts,
      String remoteAuthenticationType,
      String remoteNtlmDomain,
      String remoteNtlmHost,
      Boolean streamingEnabled) {
      this(remoteUrl, contentMaxAgeMinutes, metadataMaxAgeMinutes, autoBlock, remoteUsername, remotePassword, remotePasswordConfigured, remoteBearerToken, remoteBearerTokenConfigured, outboundProxyType, outboundProxyHost, outboundProxyPort, outboundProxyUsername, outboundProxyPassword, outboundProxyPasswordConfigured, minimumReleaseAgeMinutes, allowedRedirectHosts, remoteAuthenticationType, remoteNtlmDomain, remoteNtlmHost, streamingEnabled, null);
    }

    /** Compatibility constructor for callers without progressive proxy delivery. */
    public ProxySettings(
      String remoteUrl,
      Integer contentMaxAgeMinutes,
      Integer metadataMaxAgeMinutes,
      Boolean autoBlock,
      String remoteUsername,
      String remotePassword,
      Boolean remotePasswordConfigured,
      String remoteBearerToken,
      Boolean remoteBearerTokenConfigured,
      String outboundProxyType,
      String outboundProxyHost,
      Integer outboundProxyPort,
      String outboundProxyUsername,
      String outboundProxyPassword,
      Boolean outboundProxyPasswordConfigured,
      Integer minimumReleaseAgeMinutes,
      List<String> allowedRedirectHosts,
      String remoteAuthenticationType,
      String remoteNtlmDomain,
      String remoteNtlmHost) {
      this(remoteUrl, contentMaxAgeMinutes, metadataMaxAgeMinutes, autoBlock, remoteUsername, remotePassword, remotePasswordConfigured, remoteBearerToken, remoteBearerTokenConfigured, outboundProxyType, outboundProxyHost, outboundProxyPort, outboundProxyUsername, outboundProxyPassword, outboundProxyPasswordConfigured, minimumReleaseAgeMinutes, allowedRedirectHosts, remoteAuthenticationType, remoteNtlmDomain, remoteNtlmHost, null);
    }

    /** Compatibility constructor for callers that predate upstream NTLM authentication. */
    public ProxySettings(
        String remoteUrl,
        Integer contentMaxAgeMinutes,
        Integer metadataMaxAgeMinutes,
        Boolean autoBlock,
        String remoteUsername,
        String remotePassword,
        Boolean remotePasswordConfigured,
        String remoteBearerToken,
        Boolean remoteBearerTokenConfigured,
        String outboundProxyType,
        String outboundProxyHost,
        Integer outboundProxyPort,
        String outboundProxyUsername,
        String outboundProxyPassword,
        Boolean outboundProxyPasswordConfigured,
        Integer minimumReleaseAgeMinutes,
        List<String> allowedRedirectHosts) {
      this(remoteUrl, contentMaxAgeMinutes, metadataMaxAgeMinutes, autoBlock, remoteUsername, remotePassword,
          remotePasswordConfigured, remoteBearerToken, remoteBearerTokenConfigured, outboundProxyType,
          outboundProxyHost, outboundProxyPort, outboundProxyUsername, outboundProxyPassword,
          outboundProxyPasswordConfigured, minimumReleaseAgeMinutes, allowedRedirectHosts, null, null, null);
    }

    /** Compatibility constructor for callers that predate redirect-host allowlisting. */
    public ProxySettings(
        String remoteUrl,
        Integer contentMaxAgeMinutes,
        Integer metadataMaxAgeMinutes,
        Boolean autoBlock,
        String remoteUsername,
        String remotePassword,
        Boolean remotePasswordConfigured,
        String remoteBearerToken,
        Boolean remoteBearerTokenConfigured,
        String outboundProxyType,
        String outboundProxyHost,
        Integer outboundProxyPort,
        String outboundProxyUsername,
        String outboundProxyPassword,
        Boolean outboundProxyPasswordConfigured,
        Integer minimumReleaseAgeMinutes) {
      this(remoteUrl, contentMaxAgeMinutes, metadataMaxAgeMinutes, autoBlock,
          remoteUsername, remotePassword, remotePasswordConfigured,
          remoteBearerToken, remoteBearerTokenConfigured,
          outboundProxyType, outboundProxyHost, outboundProxyPort,
          outboundProxyUsername, outboundProxyPassword, outboundProxyPasswordConfigured,
          minimumReleaseAgeMinutes, null);
    }

    /** Compatibility constructor for callers that predate npm release-age protection. */
    public ProxySettings(
        String remoteUrl,
        Integer contentMaxAgeMinutes,
        Integer metadataMaxAgeMinutes,
        Boolean autoBlock,
        String remoteUsername,
        String remotePassword,
        Boolean remotePasswordConfigured,
        String remoteBearerToken,
        Boolean remoteBearerTokenConfigured,
        String outboundProxyType,
        String outboundProxyHost,
        Integer outboundProxyPort,
        String outboundProxyUsername,
        String outboundProxyPassword,
        Boolean outboundProxyPasswordConfigured) {
      this(remoteUrl, contentMaxAgeMinutes, metadataMaxAgeMinutes, autoBlock,
          remoteUsername, remotePassword, remotePasswordConfigured,
          remoteBearerToken, remoteBearerTokenConfigured,
          outboundProxyType, outboundProxyHost, outboundProxyPort,
          outboundProxyUsername, outboundProxyPassword, outboundProxyPasswordConfigured,
          null);
    }

    public ProxySettings(
        String remoteUrl,
        Integer contentMaxAgeMinutes,
        Integer metadataMaxAgeMinutes,
        Boolean autoBlock,
        String remoteUsername,
        String remotePassword,
        Boolean remotePasswordConfigured) {
      this(remoteUrl, contentMaxAgeMinutes, metadataMaxAgeMinutes, autoBlock,
          remoteUsername, remotePassword, remotePasswordConfigured, null, null, null, null, null, null, null, null);
    }

    public ProxySettings(
        String remoteUrl,
        Integer contentMaxAgeMinutes,
        Integer metadataMaxAgeMinutes,
        Boolean autoBlock,
        String remoteUsername,
        String remotePassword,
        Boolean remotePasswordConfigured,
        String remoteBearerToken,
        Boolean remoteBearerTokenConfigured) {
      this(remoteUrl, contentMaxAgeMinutes, metadataMaxAgeMinutes, autoBlock,
          remoteUsername, remotePassword, remotePasswordConfigured,
          remoteBearerToken, remoteBearerTokenConfigured,
          null, null, null, null, null, null);
    }

    public ProxySettings(
        String remoteUrl,
        Integer contentMaxAgeMinutes,
        Integer metadataMaxAgeMinutes,
        Boolean autoBlock) {
      this(remoteUrl, contentMaxAgeMinutes, metadataMaxAgeMinutes, autoBlock,
          null, null, null, null, null, null, null, null, null, null, null);
    }

    public ProxySettings(
        String remoteUrl,
        Integer contentMaxAgeMinutes,
        Integer metadataMaxAgeMinutes,
        Boolean autoBlock,
        Integer minimumReleaseAgeMinutes) {
      this(remoteUrl, contentMaxAgeMinutes, metadataMaxAgeMinutes, autoBlock,
          null, null, null, null, null, null, null, null, null, null, null,
          minimumReleaseAgeMinutes);
    }
  }

  public record RawSettings(
      String contentDisposition) {
  }

  public record DockerSettings(
      Boolean connectorEnabled,
      Integer connectorPort,
      String connectorPublicUrl,
      Boolean httpsConnectorEnabled,
      Integer httpsConnectorPort,
      String tlsBundle) {
    public DockerSettings(Boolean connectorEnabled, Integer connectorPort, String connectorPublicUrl) {
      this(connectorEnabled, connectorPort, connectorPublicUrl, null, null, null);
    }
  }

  public record CargoSettings(
      Boolean requireAuthentication) {
  }

  /** APT distribution and signed-metadata behavior shared by hosted and proxy recipes. */
  public record AptSettings(
      String distribution,
      String component,
      List<String> architectures,
      Boolean flat,
      Boolean enforceDistribution,
      String metadataMode,
      Integer validUntilDays,
      String origin,
      String label) {
  }

  /** APK v2 namespace, signing, and upstream trust behavior. */
  public record AlpineSettings(
      List<String> distributions,
      List<String> channels,
      List<String> architectures,
      String metadataMode,
      Boolean verifyUpstreamSignatures,
      Boolean staleIfError,
      String keyFilename,
      String signatureType,
      String description,
      List<String> upstreamPublicKeys) {
  }

  /** Omitted fields preserve the current hosted Yum settings on update. */
  public record YumSettings(Integer repodataDepth, String deployPolicy) {
    public YumSettings(Integer repodataDepth) {
      this(repodataDepth, null);
    }
  }

  /** Nexus-compatible PyPI proxy settings. Empty indexPath means the upstream root index. */
  public record PypiSettings(String indexPath) {
  }

  public record GroupSettings(List<String> memberNames, String writableMember) {
    public GroupSettings(List<String> memberNames) {
      this(memberNames, null);
    }

    public GroupSettings {
      writableMember = writableMember == null || writableMember.isBlank() ? null : writableMember.trim();
    }
  }
}
