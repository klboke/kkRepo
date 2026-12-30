package com.github.klboke.kkrepo.server.repositories;

import static com.github.klboke.kkrepo.server.catalog.NexusFields.invalid;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryRecipe;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.server.alpine.AlpineSigningService;
import com.github.klboke.kkrepo.server.catalog.NexusFields;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.AlpineSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.AptSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.CargoSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.CreateCommand;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.DockerSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.GroupSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.HostedSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.ProxySettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.PypiSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.RawSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.UpdateCommand;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.YumSettings;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Translate Nexus write models into the same commands used by the admin UI. */
record NexusRepositoryRequest(
    CreateCommand command, Map<String, Object> options, List<String> policies, Signing signing) {
  // Never put the write-only signing material in the persisted Nexus options or repository view.
  record Signing(String keypair, String passphrase) {
    static final String MASK = "****";

    @Override
    public String toString() {
      return "Signing[redacted]";
    }
  }

  static NexusRepositoryRequest parse(RepositoryRecipe recipe, String pathName, Map<String, Object> body) {
    return parse(recipe, pathName, body, false);
  }

  static NexusRepositoryRequest parse(RepositoryRecipe recipe, String pathName, Map<String, Object> body, boolean oci) {
    NexusFields root = new NexusFields(body);
    String name = pathName == null ? root.required("name") : pathName;
    if (root.has("name") && !name.equals(root.text("name"))) throw invalid("name");
    if (!root.has("online")) throw invalid("online");
    NexusFields storage = root.section("storage");
    if (!storage.has("strictContentTypeValidation")) throw invalid("storage.strictContentTypeValidation");
    boolean hosted = recipe.type() == RepositoryType.HOSTED;
    boolean proxy = recipe.type() == RepositoryType.PROXY;
    boolean group = recipe.type() == RepositoryType.GROUP;
    RepositoryFormat format = recipe.format();
    Map<String, Object> options = new LinkedHashMap<>();
    if (hosted) {
      // Hosted settings round-trip the marker only. Nexus ignores the proxy-only replication
      // and firewall blocks here, and always returns a null component for Ansible Galaxy.
      if (format != RepositoryFormat.ANSIBLEGALAXY && root.section("component").flag("proprietaryComponents", false)) {
        options.put("proprietaryComponents", true);
      }
    } else {
      if (root.section("component").flag("proprietaryComponents", false)) {
        throw invalid("component.proprietaryComponents");
      }
      if (root.section("replication").flag("preemptivePullEnabled", false)) {
        throw invalid("replication.preemptivePullEnabled");
      }
      if (!"DISABLED".equals(root.section("firewall").text("mode", "DISABLED"))) throw invalid("firewall.mode");
    }
    NexusFields cleanup = root.section("cleanup");
    List<String> policies = cleanup.has("policyNames") ? cleanup.strings("policyNames") : null;
    if (policies != null && (group || policies.stream().anyMatch(String::isBlank))) throw invalid("cleanup.policyNames");
    Signing signing = parseSigning(root, recipe, pathName != null);
    NexusFields maven = root.section("maven");
    boolean maven2 = format == RepositoryFormat.MAVEN2 && !group;
    if (maven2) {
      String disposition = maven.text("contentDisposition", "ATTACHMENT");
      if (!Set.of("INLINE", "ATTACHMENT").contains(disposition)) throw invalid("maven.contentDisposition");
      options.put("contentDisposition", disposition);
      if (proxy) {
        String version = maven.required("versionPolicy");
        String layout = maven.required("layoutPolicy");
        if (!Set.of("MIXED", "SNAPSHOT", "RELEASE").contains(version)
            || !Set.of("STRICT", "PERMISSIVE").contains(layout)) throw invalid("maven");
        options.put("versionPolicy", version);
        options.put("layoutPolicy", layout);
      }
    }
    HostedSettings local = hosted ? new HostedSettings(storage.required("writePolicy"),
        maven2 ? maven.required("versionPolicy") : null, maven2 ? maven.required("layoutPolicy") : null) : null;
    NexusFields members = root.section("group");
    GroupSettings membership = group ? new GroupSettings(members.strings("memberNames"),
        members.text("writableMember")) : null;
    if (group && membership.memberNames().isEmpty()) throw invalid("group.memberNames");
    NexusFields apt = root.section("apt");
    NexusFields docker = root.section(oci ? "oci" : "docker");
    if (oci) {
      if (!"NONE".equals(root.section("cosign").text("enforcement", "NONE"))) throw invalid("cosign.enforcement");
      options.put("oci", true);
    }
    if (root.section("raw").flag("forwardQueryParameters", false)
        || root.section("npm").flag("removeQuarantinedVersions", false)
        || root.section("pypi").flag("removeQuarantinedVersions", false)) {
      throw invalid("query forwarding or quarantine");
    }
    if (format == RepositoryFormat.DOCKER) {
      if (docker.flag("v1Enabled", false) || docker.has("subdomain")) throw invalid("docker");
      options.put("forceBasicAuth", docker.flag("forceBasicAuth", true));
      if (docker.has("pathEnabled")) options.put("pathEnabled", docker.flag("pathEnabled", false));
      if (proxy) {
        NexusFields upstream = root.section(oci ? "ociProxy" : "dockerProxy");
        String indexType = upstream.text("indexType", "REGISTRY");
        if (!Set.of("HUB", "REGISTRY").contains(indexType) || upstream.flag("cacheForeignLayers", false)
            || upstream.section("ecrAuth").flag("enabled", false)) throw invalid("dockerProxy");
        options.put("indexType", indexType);
        if (upstream.has("indexUrl")) options.put("indexUrl", upstream.text("indexUrl"));
      }
    }
    if ((format == RepositoryFormat.SWIFT && proxy && root.section("swift").flag("requireAuthentication", false))
        || (format == RepositoryFormat.TERRAFORM && !hosted
            && root.section("terraform").flag("requireAuthentication", false))) {
      throw invalid("requireAuthentication");
    }
    if (format == RepositoryFormat.CONAN && proxy
        && !"V2".equals(root.section("conanProxy").text("conanVersion", "V2"))) {
      throw invalid("conanProxy.conanVersion");
    }
    if (format == RepositoryFormat.NUGET && proxy) {
      NexusFields nuget = root.section("nugetProxy");
      String nugetVersion = nuget.text("nugetVersion", "V3");
      if (!Set.of("V2", "V3").contains(nugetVersion)) throw invalid("nugetProxy.nugetVersion");
      options.put("nugetVersion", nugetVersion);
      options.put("queryCacheItemMaxAge", nuget.integer("queryCacheItemMaxAge", 3600, -1));
    }
    CreateCommand command = new CreateCommand(name, recipe.name(), root.flag("online", true),
        storage.required("blobStoreName"), storage.flag("strictContentTypeValidation", true),
        local, proxy ? proxy(root, options) : null,
        format == RepositoryFormat.RAW ? new RawSettings(root.section("raw").text("contentDisposition", "ATTACHMENT")) : null,
        format == RepositoryFormat.DOCKER ? new DockerSettings(
            docker.has("httpPort"), port(docker, "httpPort"), null,
            docker.has("httpsPort"), port(docker, "httpsPort"), null) : null,
        format == RepositoryFormat.CARGO ? new CargoSettings(root.section("cargo").flag("requireAuthentication", false)) : null,
        membership,
        format == RepositoryFormat.APT ? new AptSettings(apt.text("distribution"), null, null,
            apt.flag("flat", false), apt.flag("enforceDistribution", hosted),
            signing == null ? null : "RESIGN", null, null, null) : null,
        format == RepositoryFormat.ALPINE ? alpine(root, proxy, signing) : null,
        format == RepositoryFormat.PYPI && proxy ? new PypiSettings(root.section("pypi").text("suffix")) : null,
        format == RepositoryFormat.YUM && hosted ? yumSettings(root.section("yum")) : null,
        null, proxy ? root.text("routingRule", root.text("routingRuleName", "")) : null);
    return new NexusRepositoryRequest(command, Map.copyOf(options), policies, signing);
  }

  private static Signing parseSigning(NexusFields root, RepositoryRecipe recipe, boolean update) {
    String field = switch (recipe.format()) {
      case APT -> "aptSigning";
      case ALPINE -> "alpineSigning";
      case YUM -> recipe.type() == RepositoryType.HOSTED ? null : "yumSigning";
      default -> null;
    };
    for (String name : List.of("aptSigning", "alpineSigning", "yumSigning",
        "aptSigningRepositories", "yumSigningRepositories")) {
      if (root.has(name) && !name.equals(field)) throw invalid("signing key import");
    }
    if (field == null || !root.has(field)) return null;
    NexusFields fields = root.section(field);
    if (fields.fields().isEmpty() && (recipe.format() == RepositoryFormat.YUM
        || (recipe.format() == RepositoryFormat.APT && recipe.type() == RepositoryType.PROXY))) return null;
    String keypair = fields.required("keypair");
    String passphrase = fields.text("passphrase");
    if (!Signing.MASK.equals(keypair)) return new Signing(keypair, passphrase);
    // A GET representation can be sent back unchanged, but cannot supply a new passphrase.
    if (!update || (passphrase != null && !passphrase.isEmpty())) throw invalid(field + ".keypair");
    return null;
  }

  private static AlpineSettings alpine(NexusFields root, boolean proxy, Signing signing) {
    NexusFields alpine = root.section("alpine");
    List<String> upstream = proxy && alpine.has("upstreamPublicKeys") ? alpine.strings("upstreamPublicKeys") : null;
    if (signing == null && upstream == null) return null;
    String filename;
    try {
      filename = signing == null ? null : AlpineSigningService.nexusKeyFilename(signing.keypair());
    } catch (IllegalArgumentException malformed) {
      throw invalid("alpineSigning.keypair");
    }
    return new AlpineSettings(null, null, null, signing == null ? null : "RESIGN",
        true, null, filename, null, null, upstream);
  }

  private static Integer port(NexusFields docker, String key) {
    return docker.has(key) ? docker.integer(key, 0, 1) : null;
  }

  private static ProxySettings proxy(NexusFields root, Map<String, Object> options) {
    NexusFields remote = root.section("proxy");
    NexusFields negative = root.section("negativeCache");
    boolean enabled = negative.flag("enabled", true);
    int ttl = negative.integer("timeToLive", 1440, 0);
    options.put("negativeCacheMinutes", enabled ? ttl : 0);
    options.put("negativeCacheEnabled", enabled);
    options.put("negativeCacheTtl", ttl);
    NexusFields http = root.section("httpClient");
    NexusFields connection = http.section("connection");
    if (remote.flag("preserveEncodedCharacters", false) || connection.flag("useTrustStore", false)
        || connection.flag("enableCircularRedirects", false) || connection.flag("enableCookies", false)
        || connection.has("userAgentSuffix") || connection.integer("retries", 0, 0) != 0) {
      throw invalid("custom proxy transport settings");
    }
    if (connection.has("timeout")) options.put("timeout", connection.integer("timeout", 60, 1));
    if (connection.has("retries")) options.put("retries", 0);
    NexusFields auth = http.section("authentication");
    String type = auth.text("type", "username");
    if (!Set.of("username", "ntlm", "bearerToken").contains(type)) throw invalid("httpClient.authentication.type");
    boolean basic = http.has("authentication") && !type.equals("bearerToken");
    boolean bearer = type.equals("bearerToken");
    String user = basic ? auth.required("username") : "";
    String password = basic ? secret(auth.text("password")) : null;
    String token = bearer ? secret(auth.text("bearerToken")) : null;
    return new ProxySettings(remote.required("remoteUrl"), remote.integer("contentMaxAge", 1440, -1),
        remote.integer("metadataMaxAge", 1440, -1), http.flag("autoBlock", true),
        user, password, basic, token, bearer, null, null, null, null, null, null, null, null,
        "ntlm".equals(type) ? "ntlm" : "auto", auth.text("ntlmDomain", ""), auth.text("ntlmHost", ""),
        null, null, http.flag("blocked", false),
        remote.has("respectUpstreamCacheControl") ? remote.flag("respectUpstreamCacheControl", true) : null);
  }

  private static YumSettings yumSettings(NexusFields yum) {
    return new YumSettings(yum.has("repodataDepth") ? yum.integer("repodataDepth", 0, 0) : null,
        yum.text("deployPolicy"));
  }

  private static String secret(String value) {
    return "****".equals(value) ? null : value;
  }

  UpdateCommand update() {
    return new UpdateCommand(command.online(), command.blobStoreName(), command.strictContentTypeValidation(),
        command.hosted(), command.proxy(), command.raw(), command.docker(), command.cargo(), command.group(),
        command.apt(), command.alpine(), command.pypi(), command.yum(), command.conan(), command.routingRuleName());
  }
}
