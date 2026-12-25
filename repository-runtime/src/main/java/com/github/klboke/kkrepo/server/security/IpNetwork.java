package com.github.klboke.kkrepo.server.security;

import java.net.InetAddress;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/** Literal IP or CIDR. No DNS lookups, scoped addresses or abbreviated IPv4 notation. */
final class IpNetwork {
  private static final Pattern PREFIX = Pattern.compile("[0-9]{1,3}");
  private final byte[] network;
  private final int bits;

  private IpNetwork(byte[] network, int bits) {
    this.network = network;
    this.bits = bits;
    // Normalize host bits once, even for non-canonical input such as 192.0.2.17/24.
    int whole = bits / Byte.SIZE;
    int extra = bits % Byte.SIZE;
    if (extra != 0) network[whole++] &= (byte) (0xff << (Byte.SIZE - extra));
    Arrays.fill(network, whole, network.length, (byte) 0);
  }

  static InetAddress literal(String input) {
    if (input.isEmpty() || input.contains("%") || input.startsWith("[")) {
      throw new IllegalArgumentException("Expected an unscoped IP address");
    }
    InetAddress address = InetAddress.ofLiteral(input);
    if (!input.contains(":") && !input.equals(address.getHostAddress())) {
      throw new IllegalArgumentException("Expected dotted decimal IPv4");
    }
    return address;
  }

  static IpNetwork parse(String entry) {
    int slash = entry.indexOf('/');
    String ip = slash < 0 ? entry : entry.substring(0, slash);
    byte[] address = literal(ip).getAddress();
    int bits = address.length * Byte.SIZE;
    if (slash >= 0) {
      // The JDK normalizes IPv4-mapped literals to IPv4. Never reinterpret their IPv6 prefix.
      String prefix = entry.substring(slash + 1);
      if ((ip.contains(":") && address.length == 4) || !PREFIX.matcher(prefix).matches()) {
        throw new IllegalArgumentException("Invalid address or prefix");
      }
      int length = Integer.parseInt(prefix);
      if (length > bits) throw new IllegalArgumentException("Prefix length exceeds address size");
      bits = length;
    }
    return new IpNetwork(address, bits);
  }

  /** Within each address family, CIDRs are either disjoint or nested. Keep only outer ranges. */
  static IpNetwork[] disjoint(List<String> entries) {
    IpNetwork[] sorted = entries.stream().map(IpNetwork::parse).toArray(IpNetwork[]::new);
    Arrays.sort(sorted, (left, right) -> {
      int order = left.compareStart(right.network);
      return order != 0 ? order : Integer.compare(left.bits, right.bits);
    });
    int count = 0;
    for (IpNetwork range : sorted) {
      if (count == 0 || !sorted[count - 1].matches(range.network)) sorted[count++] = range;
    }
    return count == sorted.length ? sorted : Arrays.copyOf(sorted, count);
  }

  int compareStart(byte[] address) {
    int family = Integer.compare(network.length, address.length);
    return family != 0 ? family : Arrays.compareUnsigned(network, address);
  }

  boolean matches(byte[] address) {
    if (address.length != network.length) return false;
    int whole = bits / Byte.SIZE;
    for (int i = 0; i < whole; i++) {
      if (address[i] != network[i]) return false;
    }
    int extra = bits % Byte.SIZE;
    int mask = 0xff << (Byte.SIZE - extra);
    return extra == 0 || (address[whole] & mask) == (network[whole] & mask);
  }
}
