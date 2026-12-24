package com.github.klboke.kkrepo.server.security;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityAnonymousConfigRecord;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import com.github.klboke.kkrepo.server.runtime.security.SecurityValidationException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashSet;
import java.util.List;

/** Immutable part of the shared security catalog snapshot. A decision is always request-local. */
final class AnonymousSources {
  private static final int MAX_ENTRIES = 256;
  private static final AnonymousSources UNRESTRICTED = new AnonymousSources(List.of());
  private final List<IpNetwork> networks;

  private AnonymousSources(List<IpNetwork> networks) {
    this.networks = networks;
  }

  static List<String> validate(List<String> entries) {
    if (entries == null) return null; // Existing clients omit the field.
    if (entries.size() > MAX_ENTRIES) {
      throw new SecurityValidationException("Allowed sources must contain at most 256 addresses or networks.");
    }
    var unique = new LinkedHashSet<String>();
    for (int i = 0; i < entries.size(); i++) {
      String entry = entries.get(i) == null ? "" : entries.get(i).strip();
      try {
        IpNetwork.parse(entry);
      } catch (IllegalArgumentException invalid) {
        throw new SecurityValidationException("Invalid IP address or CIDR at entry " + (i + 1) + ".");
      }
      unique.add(entry);
    }
    return List.copyOf(unique);
  }

  static AnonymousSources compile(SecurityAnonymousConfigRecord config) {
    if (config == null || config.allowedSources() == null || config.allowedSources().isEmpty()) {
      return UNRESTRICTED;
    }
    return new AnonymousSources(config.allowedSources().stream().map(IpNetwork::parse).toList());
  }

  boolean allows(HttpServletRequest request) {
    if (networks.isEmpty()) return true;
    String source = ClientAddress.forAccess(request);
    if (source == null) return false;
    try {
      byte[] address = IpNetwork.literal(source).getAddress();
      for (IpNetwork network : networks) {
        if (network.matches(address)) return true;
      }
    } catch (IllegalArgumentException invalid) {
      return false;
    }
    return false;
  }
}
