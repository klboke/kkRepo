package com.github.klboke.kkrepo.server.winget;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.protocol.winget.WingetProtocol.Failure;
import com.github.klboke.kkrepo.server.config.RepositoryUrlPrefix;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Opted-in Raw proxies own installer bytes, credentials, TTL and download policy.
 * Never derive a fetch target from an arbitrary manifest or an inbound Host header.
 */
@Component
public class WingetInstallerMirrors {
  private record Binding(String source, String raw) {}
  private record Route(String origin, String local) {}

  private final List<Binding> bindings;
  private final String base;
  private final RepositoryDao repositories;
  private final WingetAuthentication authentication;

  public WingetInstallerMirrors(RepositoryDao repositories,
      @Value("${kkrepo.winget.installer-mirrors:}") String config,
      @Value("${kkrepo.security.external-base-url:}") String base,
      WingetAuthentication authentication) {
    this.authentication = authentication;
    this.repositories = repositories;
    this.base = base.replaceFirst("/+$", "");
    var parsed = new ArrayList<Binding>();
    if (!config.isBlank()) {
      if (!httpsBase(this.base)) throw new IllegalArgumentException("WinGet mirrors require an HTTPS external base URL");
      for (String entry : config.split(",", -1)) {
        String[] pair = entry.trim().split("=", -1);
        if (pair.length != 2 || !pair[0].matches("[A-Za-z0-9_.-]+") || !pair[1].matches("[A-Za-z0-9_.-]+")) {
          throw new IllegalArgumentException("Expected WinGet source=raw-proxy bindings");
        }
        parsed.add(new Binding(pair[0], pair[1]));
      }
    }
    bindings = List.copyOf(parsed);
  }

  private static boolean httpsBase(String value) {
    if (value == null) return false;
    URI uri = URI.create(value);
    return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
        && uri.getUserInfo() == null && uri.getQuery() == null && uri.getFragment() == null
        && uri.normalize().equals(uri);
  }

  void rewrite(String entry, ObjectNode manifest) {
    if (bindings.isEmpty()) return;
    List<Route> routes = new ArrayList<>();
    for (Binding binding : bindings) {
      if (!binding.source().equals(entry)) continue;
      var raw = repositories.findByName(binding.raw()).filter(r -> r.online() && r.format() == RepositoryFormat.RAW
          && r.type() == RepositoryType.PROXY && httpsBase(r.proxyRemoteUrl()))
          .orElseThrow(() -> new Failure(503, "Installer mirror unavailable"));
      String prefix = raw.proxyRemoteUrl().replaceFirst("/+$", "") + "/";
      routes.add(new Route(prefix, base + RepositoryUrlPrefix.currentPath() + raw.name() + "/"));
    }
    if (routes.isEmpty()) return;
    for (var version : manifest.path("Versions")) {
      for (var installer : version.path("Installers")) {
        if (installer.hasNonNull("Authentication") || "msstore".equals(installer.path("InstallerType").asText())) continue;
        String url = installer.path("InstallerUrl").asText();
        for (var route : routes) {
          if (!url.startsWith(route.origin())) continue;
          String suffix = url.substring(route.origin().length());
          // Restrict rewriting to static files. Leave signed, encoded or ambiguous paths untouched.
          if (!suffix.matches("[a-zA-Z0-9_./+~-]+") || suffix.startsWith("/") || suffix.endsWith("/")
              || suffix.contains("//") || !URI.create(url).normalize().toString().equals(url)) continue;
          ((ObjectNode) installer).put("InstallerUrl", route.local() + suffix);
          authentication.describe(entry, (ObjectNode) installer);
          break;
        }
      }
    }
  }
}
