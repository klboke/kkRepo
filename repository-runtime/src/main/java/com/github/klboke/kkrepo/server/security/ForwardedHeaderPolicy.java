package com.github.klboke.kkrepo.server.security;

import com.github.klboke.kkrepo.server.config.ApplicationUrls;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class ForwardedHeaderPolicy implements ApplicationUrls.Origin {
  private final Set<String> trustedProxies;
  private final List<IpNetwork> trustedNetworks;

  public ForwardedHeaderPolicy(
      @Value("${kkrepo.security.forwarded-headers.trusted-proxies:}") String trustedProxies) {
    Set<String> addresses = new HashSet<>();
    List<IpNetwork> networks = new ArrayList<>();
    if (trustedProxies != null) {
      for (String value : trustedProxies.split(",")) {
        String entry = value.trim();
        if (entry.isEmpty()) {
          continue;
        }
        if (entry.contains("/")) {
          try {
            networks.add(IpNetwork.parse(entry));
          } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                "Invalid CIDR in kkrepo.security.forwarded-headers.trusted-proxies: " + entry, e);
          }
        } else {
          addresses.add(normalize(entry));
        }
      }
    }
    // Immutable deployment configuration, rebuilt at startup on each replica.
    this.trustedProxies = Set.copyOf(addresses);
    this.trustedNetworks = List.copyOf(networks);
  }

  public boolean trusted(HttpServletRequest request) {
    if (trustedProxies.isEmpty() && trustedNetworks.isEmpty()) {
      return false;
    }
    String remote = request.getRemoteAddr();
    if (remote == null || remote.isBlank()) {
      return false;
    }
    try {
      // Only the immediate peer establishes trust; never resolve request data through DNS.
      InetAddress address = InetAddress.ofLiteral(remote.trim());
      return trusted(address);
    } catch (IllegalArgumentException ignored) {
      return false;
    }
  }

  private boolean trusted(InetAddress address) {
    if (!trustedProxies.isEmpty() && trustedProxies.contains(address.getHostAddress())) return true;
    if (trustedNetworks.isEmpty()) return false;
    byte[] bytes = address.getAddress();
    for (IpNetwork network : trustedNetworks) {
      if (network.matches(bytes)) return true;
    }
    return false;
  }

  /** Walk from the trusted peer to the first untrusted hop, ignoring client-supplied prefixes. */
  public String clientAddress(HttpServletRequest request) {
    return resolveClient(request).address();
  }

  public ClientAddress resolveClient(HttpServletRequest request) {
    String remote = request.getRemoteAddr();
    if (!trusted(request)) return new ClientAddress(remote, true);
    var headers = request.getHeaders("X-Forwarded-For");
    if (headers == null) return new ClientAddress(remote, false);
    // Read repeated fields from the right. Stop before splitting any untrusted prefix.
    List<String> lines = Collections.list(headers);
    String client = remote;
    for (int i = lines.size() - 1; i >= 0; i--) {
      String line = lines.get(i);
      int end = line.length();
      while (end >= 0) {
        int comma = line.lastIndexOf(',', end - 1);
        client = line.substring(comma + 1, end).trim();
        try {
          InetAddress address = IpNetwork.literal(client);
          if (!trusted(address)) return new ClientAddress(client, true, address);
        } catch (IllegalArgumentException invalid) {
          return new ClientAddress(remote, false);
        }
        end = comma;
      }
    }
    // Preserve the audit address, but a missing or proxy-only chain cannot identify a client.
    return new ClientAddress(client, false);
  }

  @Override
  public String serverBaseUrl(HttpServletRequest request) {
    boolean trustedForwarded = trusted(request);
    String forwardedProto = trustedForwarded ? firstHeader(request, "X-Forwarded-Proto", null) : null;
    String forwardedHost = trustedForwarded ? firstHeader(request, "X-Forwarded-Host", null) : null;
    String scheme = forwardedProto != null ? forwardedProto : request.getScheme();
    String host = forwardedHost != null ? forwardedHost : request.getServerName();
    if (scheme == null || scheme.isBlank() || host == null || host.isBlank()) {
      return "";
    }
    String portHeader = trustedForwarded ? firstHeader(request, "X-Forwarded-Port", null) : null;
    String authority = host;
    boolean bracketedIpv6WithoutPort = host.startsWith("[") && host.endsWith("]");
    if (!host.contains(":") || bracketedIpv6WithoutPort) {
      // A forwarded origin must not inherit the backend HTTP connector's port.
      // A preserved Host header may still explicitly carry the external port.
      // Requests without forwarded origin headers retain their direct connection port.
      int fallbackPort = forwardedHost != null ? -1
          : forwardedProto != null ? explicitHostPort(request) : request.getServerPort();
      int port = parsePort(portHeader, fallbackPort);
      boolean standard = ("http".equalsIgnoreCase(scheme) && port == 80)
          || ("https".equalsIgnoreCase(scheme) && port == 443);
      if (port > 0 && !standard) {
        authority = host + ":" + port;
      }
    }
    return scheme + "://" + authority;
  }

  /**
   * Resolve a local redirect target against the trusted external origin when the immediate peer is a
   * trusted proxy, so servlet containers do not expand relative locations using the backend HTTP
   * connection's scheme, host and port. A target that already starts with the servlet mount keeps
   * it; an application-relative target gains it once.
   */
  public String redirectLocation(HttpServletRequest request, String path) {
    if (!trusted(request)) {
      return path;
    }
    return serverBaseUrl(request) + mountedPath(request, path);
  }

  private static String mountedPath(HttpServletRequest request, String path) {
    String contextPath = request.getContextPath();
    if (contextPath == null || contextPath.isEmpty() || "/".equals(contextPath)) {
      return path;
    }
    return hasContextPrefix(path, contextPath) ? path : contextPath + path;
  }

  private static boolean hasContextPrefix(String path, String contextPath) {
    if (!path.startsWith("/")) {
      return false;
    }
    int end = path.length();
    int query = path.indexOf('?');
    if (query >= 0) {
      end = query;
    }
    int fragment = path.indexOf('#');
    if (fragment >= 0 && fragment < end) {
      end = fragment;
    }
    String route = path.substring(0, end);
    return route.equals(contextPath)
        || (route.startsWith(contextPath) && route.charAt(contextPath.length()) == '/');
  }

  private static int explicitHostPort(HttpServletRequest request) {
    String host = request.getHeader("Host");
    if (host == null) return -1;
    int colon = host.lastIndexOf(':');
    // Only an authority port counts; an IPv6 address's own colons do not.
    if (colon < 0 || host.indexOf(']') > colon
        || (!host.startsWith("[") && host.indexOf(':') != colon)) return -1;
    int port = parsePort(host.substring(colon + 1), -1);
    return port > 0 && port <= 65535 ? port : -1;
  }

  private static String normalize(String value) {
    try {
      return InetAddress.getByName(value).getHostAddress();
    } catch (Exception ignored) {
      return value;
    }
  }

  private static String firstHeader(HttpServletRequest request, String name, String fallback) {
    String value = request.getHeader(name);
    if (value == null || value.isBlank()) {
      return fallback;
    }
    int comma = value.indexOf(',');
    return comma < 0 ? value.trim() : value.substring(0, comma).trim();
  }

  private static int parsePort(String value, int fallback) {
    if (value == null || value.isBlank()) {
      return fallback;
    }
    try {
      return Integer.parseInt(value.trim());
    } catch (NumberFormatException e) {
      return fallback;
    }
  }
}
