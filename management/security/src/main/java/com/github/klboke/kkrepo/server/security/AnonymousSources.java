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
  private static final AnonymousSources UNRESTRICTED = new AnonymousSources(new IpNetwork[0]);
  private final IpNetwork[] networks;

  private AnonymousSources(IpNetwork[] networks) {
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
    return new AnonymousSources(IpNetwork.disjoint(config.allowedSources()));
  }

  boolean allows(HttpServletRequest request) {
    if (networks.length == 0) return true;
    ClientAddress client = ClientAddress.forAccess(request);
    if (client == null || client.address() == null) return false;
    try {
      // Trusted forwarded hops were already parsed and verified by the address filter.
      byte[] address = (client.parsed() != null ? client.parsed() : IpNetwork.literal(client.address())).getAddress();
      if (networks.length <= 8) {
        for (IpNetwork network : networks) {
          if (network.matches(address)) return true;
        }
        return false;
      }
      // The last range starting at or before the client is the only possible match.
      int low = 0;
      int high = networks.length;
      while (low < high) {
        int mid = (low + high) >>> 1;
        if (networks[mid].compareStart(address) <= 0) low = mid + 1;
        else high = mid;
      }
      return low > 0 && networks[low - 1].matches(address);
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }
}
