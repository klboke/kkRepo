package com.github.klboke.kkrepo.server.runtime.proxy;

import com.github.klboke.kkrepo.cache.LocalCache;
import com.github.klboke.kkrepo.cache.LocalCacheFactory;
import com.github.klboke.kkrepo.core.http.OutboundTlsTrust;
import com.github.klboke.kkrepo.server.runtime.security.OutboundRequestPolicy.ResolvedHttpTarget;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.HttpRoute;
import org.apache.hc.client5.http.auth.AuthScope;
import org.apache.hc.client5.http.auth.UsernamePasswordCredentials;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.config.TlsConfig;
import org.apache.hc.client5.http.impl.async.CloseableHttpAsyncClient;
import org.apache.hc.client5.http.impl.async.HttpAsyncClients;
import org.apache.hc.client5.http.impl.auth.BasicCredentialsProvider;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.DefaultHttpClientConnectionOperator;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManagerBuilder;
import org.apache.hc.client5.http.io.DetachedSocketFactory;
import org.apache.hc.client5.http.io.HttpClientConnectionOperator;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.client5.http.routing.HttpRoutePlanner;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.client5.http.ssl.TlsSocketStrategy;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.ProtocolException;
import org.apache.hc.core5.http.URIScheme;
import org.apache.hc.core5.http.config.Lookup;
import org.apache.hc.core5.http.config.RegistryBuilder;
import org.apache.hc.core5.http.io.support.ClassicRequestBuilder;
import org.apache.hc.core5.http2.HttpVersionPolicy;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.net.NamedEndpoint;
import org.apache.hc.core5.net.URIAuthority;
import org.apache.hc.core5.util.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Builds outbound HTTP clients for upstream repository traffic, optionally tunnelling through a
 * per-repository configured proxy (HTTP CONNECT or SOCKS).
 *
 * <p>HTTP proxies use Apache HttpClient 5's native CONNECT support with a per-client
 * {@code CredentialsProvider}, so HTTP proxy credentials are fully isolated per repository. SOCKS
 * clients get their own {@link DefaultHttpClientConnectionOperator} whose sockets perform the
 * RFC 1928/1929 handshake themselves (see {@link Socks5TunnelSocket}): the credentials are captured
 * in that client's socket factory, never in the JVM-global {@code java.net.Authenticator}, so
 * repositories sharing one SOCKS endpoint with different accounts stay isolated and evicting a
 * cached client drops its credentials with it.
 *
 * <p>Each distinct (owning repository, {@link OutboundProxyConfig#cacheKey()}) pair gets its own
 * pooled {@link CloseableHttpClient} in a node-local cache. Keying by owner means two repositories
 * that happen to share identical proxy settings never share one client, so an update or delete of
 * one repository can never close a pool the other repository is still streaming from. Entries
 * expire after a period without use
 * ({@code kkrepo.outbound-proxy.idle-ttl-ms}, default 1h) and the removal listener closes the
 * underlying connection pool, so a credential rotation or a repository deletion does not leave a
 * stale pool behind. {@link #close()} closes everything on application stop.
 *
 * <p>This cache is a rebuildable node-local hot cache: every replica builds its own clients on
 * demand, and losing an entry only costs a rebuild. Evictions triggered by repository
 * update/delete apply to the local node; other replicas drop their stale pools via the idle TTL.
 */
@Component
public class ProxiedHttpClientFactory implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(ProxiedHttpClientFactory.class);
  private static final int MAX_CONNECTIONS = 50;
  private static final int MAX_PER_ROUTE = 20;
  private static final String ORIGINAL_TARGET_CONTEXT =
      ProxiedHttpClientFactory.class.getName() + ".originalTarget";
  // HttpClient turns a null DNS answer into an unresolved socket address. The SOCKS socket then
  // serializes that address as RFC 1928 ATYP=domain instead of resolving it in this JVM.
  private static final DnsResolver PROXY_DNS_RESOLVER = new DnsResolver() {
    @Override
    public InetAddress[] resolve(String host) {
      return null;
    }

    @Override
    public String resolveCanonicalHostname(String host) {
      return host;
    }
  };

  private final LocalCache<String, CloseableHttpClient> cache;
  private final CloseableHttpClient directClient;
  private final CloseableHttpAsyncClient negotiatingClient;
  private final Duration idleTtl;
  private final Duration connectTimeout;
  private final Duration connectionRequestTimeout;
  private final OutboundTlsTrust tlsTrust;

  @Autowired
  public ProxiedHttpClientFactory(
      @Value("${kkrepo.outbound-proxy.idle-ttl-ms:3600000}") long idleTtlMillis,
      @Value("${kkrepo.outbound-proxy.connect-timeout-ms:10000}") long connectTimeoutMillis,
      @Value("${kkrepo.outbound-proxy.connection-request-timeout-ms:10000}") long connectionRequestTimeoutMillis,
      OutboundTlsTrust tlsTrust,
      @Value("${kkrepo.proxy.remote-http-version:HTTP_1_1}") String remoteHttpVersion) {
    this.tlsTrust = tlsTrust;
    this.idleTtl = Duration.ofMillis(Math.max(1L, idleTtlMillis));
    this.connectTimeout = Duration.ofMillis(Math.max(1L, connectTimeoutMillis));
    this.connectionRequestTimeout = Duration.ofMillis(Math.max(1L, connectionRequestTimeoutMillis));
    this.cache = LocalCacheFactory.standard()
        .<String, CloseableHttpClient>builder("outbound-proxy-clients")
        .expireAfterAccess(this.idleTtl)
        .removalListener((key, client, cause) -> closeQuietly(client))
        .build();
    this.directClient = buildDirect();
    this.negotiatingClient = prefersHttp2(remoteHttpVersion) ? buildNegotiatingClient() : null;
  }

  static boolean prefersHttp2(String configured) {
    String value = configured == null ? "" : configured.trim().toUpperCase(Locale.ROOT);
    return switch (value.replace('-', '_').replace('.', '_').replace('/', '_')) {
      case "HTTP_2", "HTTP2", "2" -> true;
      default -> false;
    };
  }

  public ProxiedHttpClientFactory(
      long idleTtlMillis, long connectTimeoutMillis, long connectionRequestTimeoutMillis,
      OutboundTlsTrust tlsTrust) {
    this(idleTtlMillis, connectTimeoutMillis, connectionRequestTimeoutMillis, tlsTrust, "HTTP_1_1");
  }

  public ProxiedHttpClientFactory(long idleTtlMillis, long connectTimeoutMillis) {
    this(idleTtlMillis, connectTimeoutMillis, 10000, OutboundTlsTrust.defaults());
  }

  public ProxiedHttpClientFactory(
      long idleTtlMillis, long connectTimeoutMillis, long connectionRequestTimeoutMillis) {
    this(idleTtlMillis, connectTimeoutMillis, connectionRequestTimeoutMillis, OutboundTlsTrust.defaults());
  }

  public ProxiedHttpClientFactory(long idleTtlMillis, long connectTimeoutMillis, OutboundTlsTrust tlsTrust) {
    this(idleTtlMillis, connectTimeoutMillis, 10000, tlsTrust);
  }

  /**
   * Returns the pooled client for the given owning repository and config, building it on first
   * use. {@code owner} is the repository identity (name); it is part of the cache key so two
   * repositories with identical proxy settings get independent clients.
   */
  public CloseableHttpClient clientFor(String owner, OutboundProxyConfig config) {
    if (config == null || !config.enabled()) {
      throw new IllegalArgumentException("outbound proxy config is not enabled");
    }
    return cache.get(cacheKey(owner, config), key -> build(config));
  }

  /**
   * Evicts the cached client owned by the given repository and closes its connection pool via the
   * removal listener. Called when that repository's outbound proxy settings change or the
   * repository is deleted, so a stale pool never lingers until the idle TTL. Other repositories
   * sharing the same proxy settings keep their own clients untouched. A no-op for absent/disabled
   * configs.
   */
  public void invalidate(String owner, OutboundProxyConfig config) {
    if (config == null || !config.enabled()) {
      return;
    }
    cache.invalidate(cacheKey(owner, config));
    cache.cleanUp();
  }

  /** Drop all authenticated pools owned by a changed/deleted repository on this node. */
  public void invalidateNtlm(String owner) {
    String prefix = "ntlm\n" + (owner == null ? "" : owner) + "\n";
    cache.asMap().keySet().stream().filter(key -> key.startsWith(prefix)).toList()
        .forEach(cache::invalidate);
    cache.cleanUp();
  }

  private static String cacheKey(String owner, OutboundProxyConfig config) {
    return (owner == null ? "" : owner) + "\n" + config.cacheKey();
  }

  /**
   * Closes every cached client and its connection pool. Invoked on application shutdown so pooled
   * connections do not outlive the process; the cache removal listener also closes any client
   * evicted by the idle TTL.
   */
  @PreDestroy
  @Override
  public void close() {
    // Removal notifications are asynchronous; application shutdown must release owned pools
    // before returning even when the notification executor is busy or stopping.
    cache.asMap().values().forEach(ProxiedHttpClientFactory::closeQuietly);
    cache.invalidateAll();
    cache.cleanUp();
    closeQuietly(directClient);
    if (negotiatingClient != null) {
      negotiatingClient.close(CloseMode.GRACEFUL);
    }
  }

  private static void closeQuietly(CloseableHttpClient client) {
    if (client == null) {
      return;
    }
    try {
      client.close();
    } catch (IOException ignored) {
      // best effort — releasing the pool is what matters
    }
  }

  /**
   * Only repository reads opt into ALPN. Authentication services, writes, NTLM and explicit
   * proxy tunnels keep their classic clients. Redirects re-enter here after policy resolution.
   */
  public ProxiedResponse executeRepositoryRead(
      String owner, OutboundProxyConfig config, String method, ResolvedHttpTarget target,
      Map<String, String> headers, long responseTimeoutMillis) throws IOException {
    if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
      throw new IllegalArgumentException("repository read requires GET or HEAD");
    }
    return execute(owner, config, method, target, headers, null, responseTimeoutMillis, null, true);
  }

  /**
   * Executes a GET/HEAD against an already validated target. The caller must
   * {@link ProxiedResponse#close()} it after draining the body so the connection returns to the pool.
   * When {@code config} is enabled, {@code owner} keys the proxy client; otherwise the shared direct
   * client is used.
   *
   * <p>Direct requests connect to policy-approved pinned IP addresses. Requests with an explicitly
   * configured repository proxy can instead carry a proxy-resolved target, in which case HTTP
   * CONNECT or SOCKS5 receives the original hostname and owns DNS resolution. The original host is
   * always retained for HTTP Host, TLS SNI, and certificate verification.
   *
   * <p>The connect timeout is configured once per cached client on its connection manager
   * ({@code kkrepo.outbound-proxy.connect-timeout-ms}), because HttpClient 5.4+ removed per-request
   * connect timeouts ({@code RequestConfig.setConnectTimeout} is deprecated). The response timeout
   * stays per-request in {@link RequestConfig}. Waiting to lease a pooled connection has its own
   * timeout ({@code kkrepo.outbound-proxy.connection-request-timeout-ms}, default 10s), independent
   * of connect and response timeouts.
   */
  @SuppressWarnings("resource") // the shared client is closed by this factory, not per request
  public ProxiedResponse execute(
      String owner,
      OutboundProxyConfig config,
      String method,
      ResolvedHttpTarget target,
      Map<String, String> headers,
      long responseTimeoutMillis)
      throws IOException {
    return execute(owner, config, method, target, headers, null, responseTimeoutMillis);
  }

  /**
   * Executes an HTTP request with an optional repeatable body against an already validated target.
   * Non-idempotent pinned requests are not retried against another approved address after an I/O
   * failure, because doing so could submit the same operation twice.
   */
  @SuppressWarnings("resource") // the shared client is closed by this factory, not per request
  public ProxiedResponse execute(
      String owner,
      OutboundProxyConfig config,
      String method,
      ResolvedHttpTarget target,
      Map<String, String> headers,
      byte[] body,
      long responseTimeoutMillis)
      throws IOException {
    return execute(owner, config, method, target, headers, body, responseTimeoutMillis, null);
  }

  /**
   * NTLM is connection-bound. Each repository, credential version and origin has a separate
   * rebuildable, idle-expiring pool. Every replica selects its pool from the current database
   * snapshot, so rotated credentials cannot reuse an older authenticated connection.
   */
  public ProxiedResponse execute(
      String owner, OutboundProxyConfig config, String method, ResolvedHttpTarget target,
      Map<String, String> headers, byte[] body, long responseTimeoutMillis, NtlmCredentials ntlm)
      throws IOException {
    return execute(owner, config, method, target, headers, body, responseTimeoutMillis, ntlm, false);
  }

  @SuppressWarnings({"resource", "deprecation"}) // Shared pools and opt-in NTLM compatibility.
  private ProxiedResponse execute(
      String owner, OutboundProxyConfig config, String method, ResolvedHttpTarget target,
      Map<String, String> headers, byte[] body, long responseTimeoutMillis, NtlmCredentials ntlm,
      boolean repositoryRead) throws IOException {
    if (target == null) {
      throw new IllegalArgumentException("resolved outbound target is required");
    }
    CloseableHttpClient client;
    if (ntlm == null) {
      client = config != null && config.enabled() ? clientFor(owner, config) : directClient;
    } else {
      String key = "ntlm\n" + (owner == null ? "" : owner) + "\n" + ntlm.cacheKey()
          + "\n" + target.uri().getScheme() + "://" + target.uri().getRawAuthority()
          + "\n" + (config == null ? "direct" : config.cacheKey());
      client = cache.get(key, ignored -> config != null && config.enabled() ? build(config) : buildDirect());
    }
    boolean proxyEnabled = config != null && config.enabled();
    RequestConfig requestConfig = RequestConfig.custom()
        .setCookieSpec(target.publicHttpsOnly()
            ? org.apache.hc.client5.http.cookie.StandardCookieSpec.IGNORE : null)
        .setConnectionRequestTimeout(Timeout.of(connectionRequestTimeout))
        .setResponseTimeout(Timeout.ofMilliseconds(Math.max(1L, responseTimeoutMillis)))
        .setTargetPreferredAuthSchemes(ntlm == null ? null : java.util.List.of("NTLM"))
        .setProxyPreferredAuthSchemes(ntlm == null ? null : java.util.List.of("Basic", "Digest"))
        .build();
    String requestMethod = method == null || method.isBlank() ? "GET" : method;
    RequestExecutor transport = repositoryRead && negotiatingClient != null && !proxyEnabled
        && URIScheme.HTTPS.same(target.uri().getScheme())
        ? (host, request, context) -> StreamingAsyncResponse.open(negotiatingClient, host, request, context)
        : client::executeOpen;
    if (target.proxyResolvesDns()) {
      if (!proxyEnabled) {
        throw new IllegalArgumentException(
            "proxy-resolved outbound target requires an enabled proxy config");
      }
      return executeAtTarget(
          transport, config, requestMethod, target.uri(), null, true, headers, body, requestConfig, ntlm);
    }
    boolean retryable =
        "GET".equalsIgnoreCase(requestMethod) || "HEAD".equalsIgnoreCase(requestMethod);
    IOException failure = null;
    for (InetAddress address : target.addresses()) {
      try {
        return executeAtTarget(
            transport, config, requestMethod, target.uri(), address, false, headers, body, requestConfig, ntlm);
      } catch (IOException e) {
        failure = e;
        if (!retryable || Thread.currentThread().isInterrupted()) {
          throw e;
        }
      }
    }
    throw failure != null ? failure : new IOException("resolved outbound target has no addresses");
  }

  @FunctionalInterface
  private interface RequestExecutor {
    ClassicHttpResponse open(HttpHost target, ClassicHttpRequest request, HttpClientContext context)
        throws IOException;
  }

  private ProxiedResponse executeAtTarget(
      RequestExecutor transport,
      OutboundProxyConfig config,
      String method,
      URI uri,
      InetAddress address,
      boolean proxyResolvesDns,
      Map<String, String> headers,
      byte[] body,
      RequestConfig requestConfig,
      NtlmCredentials ntlm)
      throws IOException {
    int port = effectivePort(uri);
    String originalHost = endpointHost(uri);
    HttpHost connectionTarget = proxyResolvesDns
        ? new HttpHost(uri.getScheme(), originalHost, port)
        : new HttpHost(uri.getScheme(), address, address.getHostAddress(), port);
    HttpHost originalTarget = new HttpHost(uri.getScheme(), originalHost, port);
    ClassicRequestBuilder requestBuilder =
        ClassicRequestBuilder.create(method).setPath(requestPath(uri));
    if (body != null) {
      requestBuilder.setEntity(body, null);
    }
    ClassicHttpRequest request = requestBuilder.build();
    if (headers != null) {
      headers.forEach((name, value) -> {
        if (name != null && value != null) {
          request.addHeader(name, value);
        }
      });
    }

    boolean plainHttpProxy = config != null
        && config.enabled()
        && config.type() == OutboundProxyConfig.Type.HTTP
        && URIScheme.HTTP.same(uri.getScheme());
    request.setScheme(uri.getScheme());
    request.setAuthority(new URIAuthority(
        plainHttpProxy && !proxyResolvesDns ? address.getHostAddress() : originalHost,
        uri.getPort()));
    if (plainHttpProxy && !proxyResolvesDns) {
      request.setHeader(HttpHeaders.HOST, hostHeader(uri));
    }

    HttpClientContext context = HttpClientContext.create();
    context.setRequestConfig(requestConfig);
    context.setAttribute(ORIGINAL_TARGET_CONTEXT, originalTarget);
    if (ntlm != null) configureNtlm(context, connectionTarget, originalTarget, config, ntlm);
    ClassicHttpResponse response = transport.open(connectionTarget, request, context);
    Map<String, String> responseHeaders = new LinkedHashMap<>();
    for (Header header : response.getHeaders()) {
      responseHeaders.putIfAbsent(header.getName(), header.getValue());
    }
    return new ProxiedResponse(response, responseHeaders);
  }

  @SuppressWarnings("deprecation") // Apache retains NTLM as an opt-in scheme for legacy servers.
  private static void configureNtlm(
      HttpClientContext context, HttpHost connectionTarget, HttpHost originalTarget,
      OutboundProxyConfig proxy, NtlmCredentials ntlm) {
    BasicCredentialsProvider credentials = new BasicCredentialsProvider();
    var upstream = new org.apache.hc.client5.http.auth.NTCredentials(
        ntlm.username(), ntlm.password().toCharArray(), ntlm.workstation(), ntlm.domain());
    // Match only the validated destination and only NTLM; never answer a proxy challenge with
    // upstream credentials. The route can use a pinned address while the request uses its host.
    for (HttpHost target : new HttpHost[] {connectionTarget, originalTarget}) {
      credentials.setCredentials(new AuthScope(target.getSchemeName(), target.getHostName(),
          target.getPort(), null, "NTLM"), upstream);
    }
    if (proxy != null && proxy.authenticated() && proxy.type() == OutboundProxyConfig.Type.HTTP) {
      credentials.setCredentials(new AuthScope(proxy.host(), proxy.port()),
          new UsernamePasswordCredentials(proxy.username(), passwordChars(proxy.password())));
    }
    context.setCredentialsProvider(credentials);
    context.setAuthSchemeRegistry(RegistryBuilder.<org.apache.hc.client5.http.auth.AuthSchemeFactory>create()
        .register("NTLM", org.apache.hc.client5.http.impl.auth.NTLMSchemeFactory.INSTANCE)
        .register("Basic", org.apache.hc.client5.http.impl.auth.BasicSchemeFactory.INSTANCE)
        .register("Digest", org.apache.hc.client5.http.impl.auth.DigestSchemeFactory.INSTANCE)
        .build());
    context.setUserToken(ntlm.cacheKey());
  }

  private static String requestPath(URI uri) {
    String path = uri.getRawPath();
    if (path == null || path.isEmpty()) {
      path = "/";
    }
    return uri.getRawQuery() == null ? path : path + "?" + uri.getRawQuery();
  }

  private static int effectivePort(URI uri) {
    if (uri.getPort() >= 0) {
      return uri.getPort();
    }
    return URIScheme.HTTPS.same(uri.getScheme()) ? 443 : 80;
  }

  static String endpointHost(URI uri) {
    // URI.getHost() keeps IPv6 literal brackets, but Apache needs the bare address for TLS peer
    // naming and request authority; its serializers add brackets back where URI syntax requires.
    String host = uri.getHost();
    if (host != null && host.startsWith("[") && host.endsWith("]")) {
      return host.substring(1, host.length() - 1);
    }
    return host;
  }

  private static String hostHeader(URI uri) {
    String host = endpointHost(uri);
    if (host.indexOf(':') >= 0) {
      host = "[" + host + "]";
    }
    return uri.getPort() >= 0 ? host + ":" + uri.getPort() : host;
  }

  private CloseableHttpClient build(OutboundProxyConfig config) {
    if (config.type() == OutboundProxyConfig.Type.SOCKS) {
      return buildSocks(config);
    }
    return buildHttp(config);
  }

  private DefaultClientTlsStrategy tlsStrategy() {
    return tlsTrust.configured()
        ? new DefaultClientTlsStrategy(tlsTrust.sslContext())
        : DefaultClientTlsStrategy.createDefault();
  }

  private PoolingHttpClientConnectionManager connectionManager() {
    return PoolingHttpClientConnectionManagerBuilder.create()
        .setTlsSocketStrategy(tlsStrategy())
        .build();
  }

  // One pool per replica. The same route planner keys both transports by the approved
  // socket address AND the original TLS name. No second DNS lookup or automatic redirect.
  private CloseableHttpAsyncClient buildNegotiatingClient() {
    var pool = PoolingAsyncClientConnectionManagerBuilder.create()
        .setTlsStrategy(tlsStrategy())
        .setDefaultTlsConfig(TlsConfig.custom().setVersionPolicy(HttpVersionPolicy.NEGOTIATE).build())
        .setDefaultConnectionConfig(defaultConnectionConfig())
        .setMaxConnTotal(MAX_CONNECTIONS)
        .setMaxConnPerRoute(MAX_PER_ROUTE)
        .build();
    var client = HttpAsyncClients.custom()
        .setConnectionManager(pool)
        .setRoutePlanner(new PinnedRoutePlanner(null, false))
        .disableContentCompression()
        .disableRedirectHandling()
        .disableAutomaticRetries()
        .build();
    client.start();
    return client;
  }

  private CloseableHttpClient buildDirect() {
    PoolingHttpClientConnectionManager connectionManager =
        connectionManager();
    configureConnectionManager(connectionManager);
    return HttpClients.custom()
        .setConnectionManager(connectionManager)
        .setRoutePlanner(new PinnedRoutePlanner(null, false))
        .disableContentCompression()
        .disableRedirectHandling()
        .build();
  }

  private CloseableHttpClient buildHttp(OutboundProxyConfig config) {
    HttpHost proxy = new HttpHost(URIScheme.HTTP.getId(), config.host(), config.port());
    PoolingHttpClientConnectionManager connectionManager = connectionManager();
    configureConnectionManager(connectionManager);
    var builder = HttpClients.custom()
        .setConnectionManager(connectionManager)
        .setRoutePlanner(new PinnedRoutePlanner(proxy, true))
        .disableContentCompression()
        .disableRedirectHandling();
    if (config.authenticated()) {
      BasicCredentialsProvider credentials = new BasicCredentialsProvider();
      credentials.setCredentials(
          new AuthScope(config.host(), config.port()),
          new UsernamePasswordCredentials(config.username(), passwordChars(config.password())));
      builder.setDefaultCredentialsProvider(credentials);
    }
    log.info("Configured outbound HTTP proxy {}:{} for upstream repository fetches",
        config.host(), config.port());
    return builder.build();
  }

  private CloseableHttpClient buildSocks(OutboundProxyConfig config) {
    // The JDK's java.net.Proxy(SOCKS) support only surfaces SOCKS5 username/password auth through
    // the JVM-global Authenticator, which cannot be scoped per repository. Instead each client gets
    // its own connection operator whose DetachedSocketFactory hands out Socks5TunnelSockets that
    // capture this config's proxy address and credentials — the RFC 1928/1929 handshake runs
    // entirely inside Socket.connect, before any TLS layering. Nothing static or JVM-global is
    // touched, so same-endpoint repositories never overwrite each other's credentials and a
    // credential clear/delete leaves no residue once the client is evicted.
    InetSocketAddress proxyAddress = new InetSocketAddress(config.host(), config.port());
    String username = config.authenticated() ? config.username() : null;
    String password = config.password();
    DetachedSocketFactory socketFactory = proxy ->
        new Socks5TunnelSocket(proxyAddress, username, password);
    Lookup<TlsSocketStrategy> tlsStrategies = RegistryBuilder.<TlsSocketStrategy>create()
        .register(URIScheme.HTTPS.getId(), tlsStrategy())
        .build();
    HttpClientConnectionOperator operator =
        new DefaultHttpClientConnectionOperator(
            socketFactory, null, PROXY_DNS_RESOLVER, tlsStrategies);
    PoolingHttpClientConnectionManager connectionManager =
        new PoolingHttpClientConnectionManager(operator, null, null, null, null);
    configureConnectionManager(connectionManager);
    log.info("Configured outbound SOCKS proxy {}:{} for upstream repository fetches",
        config.host(), config.port());
    return HttpClients.custom()
        .setConnectionManager(connectionManager)
        .setRoutePlanner(new PinnedRoutePlanner(null, true))
        .disableContentCompression()
        .disableRedirectHandling()
        .build();
  }

  /**
   * Connect timeout applied at the connection-manager level, the only non-deprecated place
   * HttpClient 5.4+ supports it.
   */
  private ConnectionConfig defaultConnectionConfig() {
    return ConnectionConfig.custom()
        .setConnectTimeout(Timeout.of(this.connectTimeout))
        .build();
  }

  private void configureConnectionManager(PoolingHttpClientConnectionManager connectionManager) {
    connectionManager.setMaxTotal(MAX_CONNECTIONS);
    connectionManager.setDefaultMaxPerRoute(MAX_PER_ROUTE);
    connectionManager.setDefaultConnectionConfig(defaultConnectionConfig());
  }

  /**
   * A username-only proxy config is valid ({@link OutboundProxyConfig#authenticated()} only requires
   * a username), so a null/blank password must be treated as an empty secret rather than dereferenced.
   */
  private static char[] passwordChars(String password) {
    return password != null ? password.toCharArray() : new char[0];
  }

  private static final class PinnedRoutePlanner implements HttpRoutePlanner {
    private final HttpHost proxy;
    private final boolean allowUnresolvedTarget;

    private PinnedRoutePlanner(HttpHost proxy, boolean allowUnresolvedTarget) {
      this.proxy = proxy;
      this.allowUnresolvedTarget = allowUnresolvedTarget;
    }

    @Override
    public HttpRoute determineRoute(
        HttpHost target, org.apache.hc.core5.http.protocol.HttpContext context)
        throws ProtocolException {
      if (target == null || (!allowUnresolvedTarget && target.getAddress() == null)) {
        throw new ProtocolException("Resolved target address is required");
      }
      Object original = context.getAttribute(ORIGINAL_TARGET_CONTEXT);
      NamedEndpoint originalTarget =
          original instanceof NamedEndpoint endpoint ? endpoint : target;
      boolean secure = URIScheme.HTTPS.same(target.getSchemeName());
      return proxy == null
          ? new HttpRoute(target, originalTarget, null, secure)
          : new HttpRoute(target, originalTarget, null, proxy, secure);
    }
  }

  // --- SOCKS5 username/password authentication -------------------------------------------------
  //
  // No JVM-global state: each SOCKS client performs the handshake (including RFC 1929 auth) in
  // its own Socks5TunnelSocket instances; see buildSocks.

  /** Live Apache response; closing it releases the pooled connection. */
  public static final class ProxiedResponse implements AutoCloseable {
    private final ClassicHttpResponse response;
    private final Map<String, String> headers;

    ProxiedResponse(ClassicHttpResponse response, Map<String, String> headers) {
      this.response = response;
      this.headers = headers;
    }

    public int status() {
      return response.getCode();
    }

    public Map<String, String> headers() {
      return headers;
    }

    public String header(String name) {
      for (Map.Entry<String, String> entry : headers.entrySet()) {
        if (entry.getKey().equalsIgnoreCase(name)) {
          return entry.getValue();
        }
      }
      return null;
    }

    public InputStream body() throws IOException {
      HttpEntity entity = response.getEntity();
      return entity != null ? entity.getContent() : java.io.InputStream.nullInputStream();
    }

    @Override
    public void close() {
      try {
        response.close();
      } catch (IOException ignored) {
        // best effort — connection release is what matters
      }
    }
  }
}
