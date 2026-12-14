package com.github.klboke.kkrepo.server.runtime.security;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class OutboundRequestPolicy {
  private final boolean allowPrivateAddresses;
  private final Set<String> allowedHosts;
  private final HostResolver hostResolver;

  @Autowired
  public OutboundRequestPolicy(
      @Value("${kkrepo.security.outbound.allow-private-addresses:false}") boolean allowPrivateAddresses,
      @Value("${kkrepo.security.outbound.allowed-hosts:}") String allowedHosts) {
    this(allowPrivateAddresses, parseHosts(allowedHosts), InetAddress::getAllByName);
  }

  OutboundRequestPolicy(
      boolean allowPrivateAddresses, String allowedHosts, HostResolver hostResolver) {
    this(allowPrivateAddresses, parseHosts(allowedHosts), hostResolver);
  }

  private OutboundRequestPolicy(
      boolean allowPrivateAddresses, Set<String> allowedHosts, HostResolver hostResolver) {
    this.allowPrivateAddresses = allowPrivateAddresses;
    this.allowedHosts = allowedHosts;
    this.hostResolver = Objects.requireNonNull(hostResolver, "hostResolver");
  }

  public static OutboundRequestPolicy allowPrivateForTests() {
    return new OutboundRequestPolicy(true, Set.of(), InetAddress::getAllByName);
  }

  /**
   * Validates a URL for configuration storage or a client-side redirect only. Server-side HTTP
   * callers must use {@link #resolveHttpTarget(String, String)} and connect through the pinned
   * transport so the approved DNS answers cannot be discarded before connection establishment.
   */
  public URI validateHttpUri(String rawUrl, String purpose) {
    return validateHttpUri(rawUrl, purpose, false);
  }

  /**
   * Validates a URL for storage, optionally delegating hostname resolution to an explicitly
   * configured repository proxy.
   */
  public URI validateHttpUri(String rawUrl, String purpose, boolean proxyResolvesDns) {
    if (rawUrl == null || rawUrl.isBlank()) {
      throw new SecurityValidationException(purpose + " URL is required");
    }
    try {
      return validateHttpUri(new URI(rawUrl), purpose, proxyResolvesDns);
    } catch (URISyntaxException e) {
      throw new SecurityValidationException(purpose + " URL is not valid: " + e.getMessage(), e);
    }
  }

  /** See {@link #validateHttpUri(String, String)}. */
  public URI validateHttpUri(URI uri, String purpose) {
    return validateHttpUri(uri, purpose, false);
  }

  /** See {@link #validateHttpUri(String, String, boolean)}. */
  public URI validateHttpUri(URI uri, String purpose, boolean proxyResolvesDns) {
    String host = validatedHost(uri, purpose);
    if (allowedHosts.contains(normalizeHost(host))) {
      return uri;
    }
    return resolveHttpTarget(uri, purpose, proxyResolvesDns).uri();
  }

  /**
   * Validates an outbound HTTP URL and captures the exact DNS answers approved by the policy.
   * Callers must connect to one of {@link ResolvedHttpTarget#addresses()} instead of resolving the
   * host name again; otherwise a DNS change between validation and connect can bypass the address
   * checks.
   */
  public ResolvedHttpTarget resolveHttpTarget(String rawUrl, String purpose) {
    return resolveHttpTarget(rawUrl, purpose, false);
  }

  /**
   * Validates an outbound target. When {@code proxyResolvesDns} is true, the returned capability
   * carries the original hostname instead of locally resolved addresses so the configured proxy can
   * apply its own DNS and hostname-routing policy.
   */
  public ResolvedHttpTarget resolveHttpTarget(
      String rawUrl, String purpose, boolean proxyResolvesDns) {
    if (rawUrl == null || rawUrl.isBlank()) {
      throw new SecurityValidationException(purpose + " URL is required");
    }
    try {
      return resolveHttpTarget(new URI(rawUrl), purpose, proxyResolvesDns);
    } catch (URISyntaxException e) {
      throw new SecurityValidationException(purpose + " URL is not valid: " + e.getMessage(), e);
    }
  }

  public ResolvedHttpTarget resolveHttpTarget(URI uri, String purpose) {
    return resolveHttpTarget(uri, purpose, false);
  }

  /** Public HTTPS mode never inherits global private-address or allowed-host exceptions. */
  public ResolvedHttpTarget resolvePublicHttpsTarget(String rawUrl, String purpose) {
    if (rawUrl == null || rawUrl.isBlank()) {
      throw new SecurityValidationException(purpose + " URL is required");
    }
    URI uri;
    try {
      uri = new URI(rawUrl);
    } catch (URISyntaxException e) {
      // Expected validation failure: do not retain a signed URL in the diagnostic.
      throw new SecurityValidationException(purpose + " URL is not valid");
    }
    if (!"https".equalsIgnoreCase(uri.getScheme())) {
      throw new SecurityValidationException(purpose + " URL must be https");
    }
    ResolvedHttpTarget target = new OutboundRequestPolicy(false, Set.of(), hostResolver)
        .resolveHttpTarget(uri, purpose, false);
    for (InetAddress address : target.addresses()) {
      if (nonPublicAddress(address)) {
        throw new AddressRejectedException(
            purpose + " URL resolves to a non-public address", address, "NON_PUBLIC_ADDRESS");
      }
    }
    return new ResolvedHttpTarget(target.uri(), target.addresses(), false, true);
  }

  private static boolean nonPublicAddress(InetAddress address) {
    byte[] raw = address.getAddress();
    int a = raw[0] & 0xff;
    int b = raw[1] & 0xff;
    if (address instanceof Inet4Address) {
      int c = raw[2] & 0xff;
      return a >= 240
          || (a == 100 && b >= 64 && b <= 127)
          || (a == 192 && b == 0 && (c == 0 || c == 2))
          || (a == 192 && b == 88 && c == 99)
          || (a == 198 && (b == 18 || b == 19))
          || (a == 198 && b == 51 && c == 100)
          || (a == 203 && b == 0 && c == 113);
    }
    // Public IPv6 unicast only; exclude documentation and transition ranges.
    return (a & 0xe0) != 0x20
        || (a == 0x3f && b == 0xff)
        || (a == 0x20 && b == 0x02)
        || (a == 0x20 && b == 0x01 && ((raw[2] & 0xff) & 0xfe) == 0)
        || (a == 0x20 && b == 0x01 && (raw[2] & 0xff) == 0x0d && (raw[3] & 0xff) == 0xb8);
  }

  public ResolvedHttpTarget resolveHttpTarget(
      URI uri, String purpose, boolean proxyResolvesDns) {
    String host = validatedHost(uri, purpose);
    if (proxyResolvesDns) {
      validateProxyResolvedHost(host, purpose);
      return new ResolvedHttpTarget(uri, List.of(), true);
    }
    InetAddress[] addresses;
    try {
      addresses = hostResolver.resolve(host);
    } catch (UnknownHostException e) {
      throw new SecurityValidationException(purpose + " URL host cannot be resolved: " + host, e);
    }
    if (addresses == null || addresses.length == 0) {
      throw new SecurityValidationException(purpose + " URL host cannot be resolved: " + host);
    }
    for (InetAddress address : addresses) {
      if (address == null) {
        throw new SecurityValidationException(purpose + " URL host cannot be resolved: " + host);
      }
    }
    boolean addressChecksRequired =
        !allowPrivateAddresses && !allowedHosts.contains(normalizeHost(host));
    if (addressChecksRequired) {
      for (InetAddress address : addresses) {
        if (blockedAddress(address)) {
          throw privateOrLocalAddress(purpose, host, address);
        }
      }
    }
    return new ResolvedHttpTarget(uri, Arrays.asList(addresses), false);
  }

  private void validateProxyResolvedHost(String host, String purpose) {
    String normalized = normalizeHost(host);
    if (allowPrivateAddresses || allowedHosts.contains(normalized)) {
      return;
    }
    InetAddress literal = literalAddress(normalized);
    if (literal != null && blockedAddress(literal)) {
      throw privateOrLocalAddress(purpose, host, literal);
    }
    if (isLocalOnlyHost(normalized)) {
      throw new SecurityValidationException(purpose + " URL uses a local-only host: " + host);
    }
  }

  private static AddressRejectedException privateOrLocalAddress(
      String purpose, String host, InetAddress address) {
    return new AddressRejectedException(
        purpose + " URL resolves to a private or local address: " + host + " -> " + address.getHostAddress(),
        address, "PRIVATE_OR_LOCAL_ADDRESS");
  }

  /** The blocked address and reason are intended for server-side diagnostics. */
  public static final class AddressRejectedException extends SecurityValidationException {
    private final String address;
    private final String reason;

    private AddressRejectedException(String message, InetAddress address, String reason) {
      super(message);
      this.address = address.getHostAddress();
      this.reason = reason;
    }

    public String address() {
      return address;
    }

    public String reason() {
      return reason;
    }
  }

  private static InetAddress literalAddress(String host) {
    try {
      return InetAddress.ofLiteral(host);
    } catch (IllegalArgumentException ignored) {
      return null;
    }
  }

  private static boolean isLocalOnlyHost(String host) {
    return host.equals("localhost")
        || host.endsWith(".localhost")
        || host.equals("local")
        || host.endsWith(".local")
        || host.equals("home.arpa")
        || host.endsWith(".home.arpa");
  }

  private String validatedHost(URI uri, String purpose) {
    if (uri == null) {
      throw new SecurityValidationException(purpose + " URL is required");
    }
    String scheme = uri.getScheme();
    if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
      throw new SecurityValidationException(purpose + " URL must be http or https");
    }
    if (uri.getUserInfo() != null) {
      throw new SecurityValidationException(purpose + " URL must not include user info");
    }
    String host = uri.getHost();
    if (host == null || host.isBlank()) {
      throw new SecurityValidationException(purpose + " URL must have a host");
    }
    if (uri.getPort() == 0 || uri.getPort() > 65535) {
      throw new SecurityValidationException(purpose + " URL has an invalid port");
    }
    return host;
  }

  private boolean blockedAddress(InetAddress address) {
    return address.isAnyLocalAddress()
        || address.isLoopbackAddress()
        || address.isLinkLocalAddress()
        || address.isSiteLocalAddress()
        || address.isMulticastAddress()
        || isIpv4MetadataAddress(address)
        || isIpv6UniqueLocal(address);
  }

  private static boolean isIpv4MetadataAddress(InetAddress address) {
    if (!(address instanceof Inet4Address)) {
      return false;
    }
    byte[] raw = address.getAddress();
    int a = raw[0] & 0xff;
    int b = raw[1] & 0xff;
    return (a == 169 && b == 254) || a == 0 || a == 127;
  }

  private static boolean isIpv6UniqueLocal(InetAddress address) {
    if (!(address instanceof Inet6Address)) {
      return false;
    }
    int first = address.getAddress()[0] & 0xff;
    return (first & 0xfe) == 0xfc;
  }

  private static Set<String> parseHosts(String value) {
    if (value == null || value.isBlank()) {
      return Set.of();
    }
    return Arrays.stream(value.split(","))
        .map(OutboundRequestPolicy::normalizeHost)
        .filter(host -> !host.isBlank())
        .collect(Collectors.toUnmodifiableSet());
  }

  private static String normalizeHost(String host) {
    String value = host == null ? "" : host.trim().toLowerCase(Locale.ROOT);
    if (value.startsWith("[") && value.endsWith("]")) {
      value = value.substring(1, value.length() - 1);
    }
    while (value.endsWith(".")) {
      value = value.substring(0, value.length() - 1);
    }
    return value;
  }

  @FunctionalInterface
  interface HostResolver {
    InetAddress[] resolve(String host) throws UnknownHostException;
  }

  /** Policy-issued connection capability; only this class can create a validated instance. */
  public static final class ResolvedHttpTarget {
    private final URI uri;
    private final List<InetAddress> addresses;
    private final boolean proxyResolvesDns;
    private final boolean publicHttpsOnly;

    private ResolvedHttpTarget(
        URI uri, List<InetAddress> addresses, boolean proxyResolvesDns) {
      this(uri, addresses, proxyResolvesDns, false);
    }

    private ResolvedHttpTarget(
        URI uri, List<InetAddress> addresses, boolean proxyResolvesDns, boolean publicHttpsOnly) {
      this.uri = uri;
      this.addresses = List.copyOf(addresses);
      this.proxyResolvesDns = proxyResolvesDns;
      this.publicHttpsOnly = publicHttpsOnly;
    }

    public URI uri() {
      return uri;
    }

    public List<InetAddress> addresses() {
      return addresses;
    }

    public boolean proxyResolvesDns() {
      return proxyResolvesDns;
    }

    public boolean publicHttpsOnly() {
      return publicHttpsOnly;
    }
  }
}
