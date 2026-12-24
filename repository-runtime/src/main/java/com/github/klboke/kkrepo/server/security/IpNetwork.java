package com.github.klboke.kkrepo.server.security;

import java.net.InetAddress;

/** Literal IP or CIDR. No DNS lookups, scoped addresses or abbreviated IPv4 notation. */
final class IpNetwork {
  private final byte[] network;
  private final int bits;

  private IpNetwork(byte[] network, int bits) {
    this.network = network;
    this.bits = bits;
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
      if ((ip.contains(":") && address.length == 4) || !prefix.matches("[0-9]{1,3}")) {
        throw new IllegalArgumentException("Invalid address or prefix");
      }
      int length = Integer.parseInt(prefix);
      if (length > bits) throw new IllegalArgumentException("Prefix length exceeds address size");
      bits = length;
    }
    return new IpNetwork(address, bits);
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
