package com.github.klboke.kkrepo.server.runtime.proxy;

import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import com.github.klboke.kkrepo.server.runtime.security.OutboundRequestPolicy;
import com.github.klboke.kkrepo.server.runtime.security.RedirectHosts;
import com.github.klboke.kkrepo.server.runtime.security.SecurityValidationException;
import com.github.klboke.kkrepo.server.runtime.metrics.KkRepoMetrics;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Outbound HTTP client used by repository proxy facets. It validates and pins DNS answers before
 * delegating GET/HEAD streaming to the shared Apache client factory.
 */
@Component
public class HttpRemoteFetcher {
  private static final Logger log = LoggerFactory.getLogger(HttpRemoteFetcher.class);

  private static final int MAX_REDIRECTS = 5;
  private static final Duration DEFAULT_SEARCH_TIMEOUT = Duration.ofSeconds(30);
  private static final Duration DEFAULT_METADATA_TIMEOUT = Duration.ofSeconds(60);
  private static final Duration DEFAULT_CONTENT_TIMEOUT = Duration.ofSeconds(120);
  private static final Duration DEFAULT_HEAD_TIMEOUT = Duration.ofSeconds(5);
  private static final int DEFAULT_BODY_READ_RETRY_ATTEMPTS = 1;
  private static final DateTimeFormatter RFC1123 =
      DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneOffset.UTC);

  private final ProxiedHttpClientFactory proxyFactory;
  private final OutboundRequestPolicy outboundPolicy;
  private final KkRepoMetrics metrics;
  private final Duration searchTimeout;
  private final Duration metadataTimeout;
  private final Duration contentTimeout;
  private final Duration headTimeout;
  private final int bodyReadRetryAttempts;
  private RepositoryOutboundBlock outboundBlock;

  @Autowired
  void setOutboundBlock(RepositoryOutboundBlock outboundBlock) {
    this.outboundBlock = outboundBlock;
  }

  public HttpRemoteFetcher(OutboundRequestPolicy outboundPolicy) {
    this(outboundPolicy, null);
  }

  public HttpRemoteFetcher(OutboundRequestPolicy outboundPolicy, KkRepoMetrics metrics) {
    this(
        outboundPolicy,
        metrics,
        null,
        "HTTP_1_1",
        DEFAULT_SEARCH_TIMEOUT.toSeconds(),
        DEFAULT_METADATA_TIMEOUT.toSeconds(),
        DEFAULT_CONTENT_TIMEOUT.toSeconds(),
        DEFAULT_HEAD_TIMEOUT.toSeconds(),
        DEFAULT_BODY_READ_RETRY_ATTEMPTS);
  }

  @Autowired
  public HttpRemoteFetcher(
      OutboundRequestPolicy outboundPolicy,
      KkRepoMetrics metrics,
      ProxiedHttpClientFactory proxyFactory,
      @Value("${kkrepo.proxy.remote-http-version:HTTP_1_1}") String remoteHttpVersion,
      @Value("${kkrepo.proxy.search-timeout-seconds:30}") long searchTimeoutSeconds,
      @Value("${kkrepo.proxy.metadata-timeout-seconds:60}") long metadataTimeoutSeconds,
      @Value("${kkrepo.proxy.content-timeout-seconds:${kkrepo.proxy.get-timeout-seconds:120}}") long contentTimeoutSeconds,
      @Value("${kkrepo.proxy.head-timeout-seconds:5}") long headTimeoutSeconds,
      @Value("${kkrepo.proxy.body-read-retry-attempts:1}") int bodyReadRetryAttempts) {
    this.outboundPolicy = outboundPolicy;
    this.metrics = metrics;
    this.proxyFactory = proxyFactory;
    this.searchTimeout = Duration.ofSeconds(Math.max(1L, searchTimeoutSeconds));
    this.metadataTimeout = Duration.ofSeconds(Math.max(1L, metadataTimeoutSeconds));
    this.contentTimeout = Duration.ofSeconds(Math.max(1L, contentTimeoutSeconds));
    this.headTimeout = Duration.ofSeconds(Math.max(1L, headTimeoutSeconds));
    this.bodyReadRetryAttempts = Math.max(0, bodyReadRetryAttempts);
    if (httpVersion(remoteHttpVersion) == HttpClient.Version.HTTP_2) {
      log.warn(
          "kkrepo.proxy.remote-http-version=HTTP_2 is ignored because DNS-pinned outbound "
              + "connections currently use Apache HttpClient 5 classic (HTTP/1.1)");
    }
  }

  /** Issues a conditional GET (or HEAD) and returns the streaming body for the caller to drain. */
  public Result fetch(Request req) throws IOException {
    if (metrics == null) {
      return fetchInternal(req, 0);
    }
    Timer.Sample sample = metrics.startTimer();
    try {
      Result result = fetchInternal(req, 0);
      metrics.recordProxyRemote(
          req.repository(),
          req.format(),
          req.method(),
          remoteHost(req.url()),
          result.status(),
          null,
          sample);
      return result;
    } catch (RepositoryOutboundBlock.Blocked blocked) {
      throw blocked;
    } catch (IOException | RuntimeException e) {
      metrics.recordProxyRemote(
          req.repository(),
          req.format(),
          req.method(),
          remoteHost(req.url()),
          0,
          e,
          sample);
      throw e;
    }
  }

  public <T> T fetchWithBodyRetry(Request req, String logicalPath, ResultHandler<T> handler)
      throws IOException {
    int attempt = 1;
    int attempts = bodyReadRetryAttempts + 1;
    while (true) {
      Result result = null;
      try {
        result = fetch(req);
        try (Result closeable = result) {
          return handler.handle(closeable);
        }
      } catch (UpstreamBodyReadException e) {
        IOException bodyFailure = e.ioCause();
        if (attempt >= attempts) {
          throw new IOException(
              "Upstream IO error while reading body: " + exceptionMessage(bodyFailure),
              bodyFailure);
        }
        logBodyRetry(req, logicalPath, attempt, attempts, bodyFailure);
        attempt++;
      }
    }
  }

  private Result fetchInternal(Request req, int redirects) throws IOException {
    checkOutbound(req);
    if (proxyFactory == null) {
      throw new IllegalStateException("Outbound HTTP client factory is required");
    }
    try {
      return fetchInternal(req, redirects, resolveTarget(req, redirects == 0 ? "remote fetch" : "remote redirect", redirects));
    } catch (SecurityValidationException e) {
      // Tag only transport validation failures, never a caller's response/scan policy failure.
      throw new RemoteRequestRejectedException(e);
    }
  }

  void checkOutbound(Request req) throws RepositoryOutboundBlock.Blocked {
    if (outboundBlock != null) outboundBlock.check(req.repository());
  }

  private OutboundRequestPolicy.ResolvedHttpTarget resolveTarget(
      Request req, String purpose, int redirects) {
    try {
      return req.resolvedTarget(outboundPolicy, purpose);
    } catch (OutboundRequestPolicy.AddressRejectedException e) {
      log.warn("Proxy upstream address rejected: repository={} method={} redirectHop={} host={} address={} reason={}",
          req.repository(), req.method(), redirects, remoteHost(req.url()), e.address(), e.reason());
      throw e;
    }
  }

  private Result fetchInternal(
      Request req,
      int redirects,
      OutboundRequestPolicy.ResolvedHttpTarget target)
      throws IOException {
    URI uri = target.uri();
    Map<String, String> headers = new LinkedHashMap<>();
    // Caller-supplied headers first, so the standard transport headers below always win and a
    // caller cannot accidentally replace the security-relevant ones.
    for (Map.Entry<String, String> extra : req.extraHeaders().entrySet()) {
      if (extra.getKey() != null && extra.getValue() != null && !extra.getValue().isBlank()) {
        headers.put(extra.getKey(), extra.getValue());
      }
    }
    headers.put("Accept", req.accept() == null || req.accept().isBlank() ? "*/*" : req.accept());
    headers.put("User-Agent", "kkrepo/0.1");
    if (req.byteRange() != null) {
      headers.put("Range", req.byteRange().range());
      if (req.byteRange().ifRange() != null) headers.put("If-Range", req.byteRange().ifRange());
      headers.put("Accept-Encoding", "identity");
    }
    if (req.etag() != null && !req.etag().isBlank()) {
      headers.put("If-None-Match", "\"" + req.etag() + "\"");
    }
    if (req.lastModified() != null) {
      headers.put("If-Modified-Since", RFC1123.format(req.lastModified()));
    }
    if (req.authorizationHeader() != null && !req.authorizationHeader().isBlank()) {
      headers.put("Authorization", req.authorizationHeader());
    }
    if (req.requestBody() != null) {
      headers.put(
          "Content-Type",
          req.requestContentType() == null || req.requestContentType().isBlank()
              ? "application/octet-stream"
              : req.requestContentType());
    }
    Duration timeout = requestTimeout(req);
    OutboundProxyConfig proxy = OutboundProxyConfig.forTarget(req.outboundProxy(), req.url());
    ProxiedHttpClientFactory.ProxiedResponse response = null;
    try {
      if (req.ntlmCredentials() == null) {
        response = proxyFactory.execute(req.repository(), proxy, req.method(),
            target, headers, req.requestBody(), timeout.toMillis());
      } else {
        response = proxyFactory.execute(req.repository(), proxy, req.method(),
            target, headers, req.requestBody(), timeout.toMillis(), req.ntlmCredentials());
      }
      String location = redirectLocation(response);
      if (location != null) {
        int redirectStatus = response.status();
        Map<String, String> redirectHeaders = response.headers();
        response.close();
        if (redirects >= MAX_REDIRECTS) {
          throw new IOException("Too many redirects fetching from " + uri.getHost());
        }
        URI redirected;
        try {
          redirected = uri.resolve(location);
        } catch (IllegalArgumentException e) {
          // A malformed upstream Location is a transport failure, so groups can try other members.
          throw new IOException("Invalid redirect URI returned by upstream", e);
        }
        String redirectAuthorization = req.authorizationHeaderForRedirect(uri, redirected);
        String redirectTrustedHost = req.trustedHostForRedirect(uri, redirected);
        boolean preserveBody = redirectStatus == 307 || redirectStatus == 308;
        Request redirectedRequest = new Request(
            redirected.toString(),
            req.etag(),
            req.lastModified(),
            req.timeout(),
            req.timeoutProfile(),
            req.headOnly(),
            req.repository(),
            req.format(),
            redirectTrustedHost,
            redirectAuthorization,
            req.allowedUnsignedRedirectHosts(),
            req.outboundProxy(),
            req.accept(),
            preserveBody ? req.requestBody() : null,
            preserveBody ? req.requestContentType() : null,
            req.ntlmCredentialsForRedirect(uri, redirected),
            req.repositoryOrigin(), req.redirectPolicy(), req.byteRange(), req.extraHeaders());
        Result redirectedResult = fetchInternal(redirectedRequest, redirects + 1);
        return redirectedResult.withInheritedHeaders(redirectHeaders);
      }
      return new Result(response.status(), response.headers(), releaseOnClose(response));
    } catch (IOException | RuntimeException e) {
      if (response != null) {
        response.close();
      }
      throw e;
    }
  }

  /**
   * Wraps the proxied response body so that draining/closing the {@link Result} also closes the
   * underlying Apache response, guaranteeing the pooled connection is released even for entity-less
   * responses (HEAD, 304, errors).
   */
  private static InputStream releaseOnClose(ProxiedHttpClientFactory.ProxiedResponse response) throws IOException {
    InputStream body = response.body();
    return new java.io.FilterInputStream(body) {
      @Override
      public void close() throws java.io.IOException {
        try {
          super.close();
        } finally {
          response.close();
        }
      }
    };
  }

  private static String redirectLocation(ProxiedHttpClientFactory.ProxiedResponse response) {
    int status = response.status();
    if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
      String location = response.header("Location");
      return location == null || location.isBlank() ? null : location;
    }
    return null;
  }

  Duration requestTimeout(Request req) {
    if (req.timeout() != null) {
      return req.timeout();
    }
    if (req.headOnly()) {
      return headTimeout;
    }
    return switch (req.timeoutProfile()) {
      case SEARCH -> searchTimeout;
      case METADATA -> metadataTimeout;
      case CONTENT, DEFAULT -> contentTimeout;
    };
  }

  private static String remoteHost(String url) {
    try {
      String host = URI.create(url).getHost();
      return host == null || host.isBlank() ? "unknown" : host;
    } catch (RuntimeException ignored) {
      return "unknown";
    }
  }

  static HttpClient.Version httpVersion(String configured) {
    String value = configured == null ? "" : configured.trim().toUpperCase(Locale.ROOT);
    value = value.replace('-', '_').replace('.', '_').replace('/', '_');
    return switch (value) {
      case "HTTP_2", "HTTP2", "2" -> HttpClient.Version.HTTP_2;
      default -> HttpClient.Version.HTTP_1_1;
    };
  }

  private static void logBodyRetry(
      Request req, String logicalPath, int attempt, int attempts, Throwable failure) {
    log.warn(
        "Proxy upstream body read failed for repository={} path={} attempt={}/{} cause={}: {}; retrying upstream GET",
        req.repository(),
        logicalPath,
        attempt,
        attempts,
        failure.getClass().getSimpleName(),
        exceptionMessage(failure));
  }

  private static String exceptionMessage(Throwable error) {
    String message = error.getMessage();
    return message == null || message.isBlank()
        ? error.getClass().getSimpleName()
        : message;
  }

  @FunctionalInterface
  public interface ResultHandler<T> {
    T handle(Result result) throws IOException;
  }

  /** A rejected outbound request. Direct repository reads retain the existing HTTP 400 response. */
  public static final class RemoteRequestRejectedException extends SecurityValidationException {
    private RemoteRequestRejectedException(SecurityValidationException cause) {
      super(cause.getMessage(), cause);
    }
  }

  public enum TimeoutProfile {
    DEFAULT,
    SEARCH,
    METADATA,
    CONTENT
  }

  public record ByteRange(String range, String ifRange) {}

  public record Request(
      String url,
      String etag,
      Instant lastModified,
      Duration timeout,
      TimeoutProfile timeoutProfile,
      boolean headOnly,
      String repository,
      String format,
      String trustedHost,
      String authorizationHeader,
      Set<String> allowedUnsignedRedirectHosts,
      OutboundProxyConfig outboundProxy,
      String accept,
      byte[] requestBody,
      String requestContentType,
      NtlmCredentials ntlmCredentials,
      RepositoryOrigin repositoryOrigin,
      com.github.klboke.kkrepo.server.runtime.security.ProxyRedirectPolicy redirectPolicy,
      ByteRange byteRange,
      Map<String, String> extraHeaders) {
    public Request(
      String url,
      String etag,
      Instant lastModified,
      Duration timeout,
      TimeoutProfile timeoutProfile,
      boolean headOnly,
      String repository,
      String format,
      String trustedHost,
      String authorizationHeader,
      Set<String> allowedUnsignedRedirectHosts,
      OutboundProxyConfig outboundProxy,
      String accept,
      byte[] requestBody,
      String requestContentType,
      NtlmCredentials ntlmCredentials,
      RepositoryOrigin repositoryOrigin,
      com.github.klboke.kkrepo.server.runtime.security.ProxyRedirectPolicy redirectPolicy) {
      this(url, etag, lastModified, timeout, timeoutProfile, headOnly, repository, format, trustedHost, authorizationHeader, allowedUnsignedRedirectHosts, outboundProxy, accept, requestBody, requestContentType, ntlmCredentials, repositoryOrigin, redirectPolicy, null, null);
    }

    /** Existing callers retain the strict redirect default. */
    public Request(
        String url, String etag, Instant lastModified, Duration timeout, TimeoutProfile timeoutProfile,
        boolean headOnly, String repository, String format, String trustedHost, String authorizationHeader,
        Set<String> allowedUnsignedRedirectHosts, OutboundProxyConfig outboundProxy, String accept,
        byte[] requestBody, String requestContentType, NtlmCredentials ntlmCredentials,
        RepositoryOrigin repositoryOrigin) {
      this(url, etag, lastModified, timeout, timeoutProfile, headOnly, repository, format, trustedHost,
          authorizationHeader, allowedUnsignedRedirectHosts, outboundProxy, accept, requestBody,
          requestContentType, ntlmCredentials, repositoryOrigin, null);
    }
    /** Compatibility constructor for requests without return-to-origin credentials. */
    public Request(
        String url, String etag, Instant lastModified, Duration timeout, TimeoutProfile timeoutProfile,
        boolean headOnly, String repository, String format, String trustedHost, String authorizationHeader,
        Set<String> allowedUnsignedRedirectHosts, OutboundProxyConfig outboundProxy, String accept,
        byte[] requestBody, String requestContentType, NtlmCredentials ntlmCredentials) {
      this(url, etag, lastModified, timeout, timeoutProfile, headOnly, repository, format, trustedHost,
          authorizationHeader, allowedUnsignedRedirectHosts, outboundProxy, accept, requestBody,
          requestContentType, ntlmCredentials, null);
    }

    /** Compatibility constructor for callers that predate upstream NTLM authentication. */
    public Request(
        String url,
        String etag,
        Instant lastModified,
        Duration timeout,
        TimeoutProfile timeoutProfile,
        boolean headOnly,
        String repository,
        String format,
        String trustedHost,
        String authorizationHeader,
        Set<String> allowedUnsignedRedirectHosts,
        OutboundProxyConfig outboundProxy,
        String accept,
        byte[] requestBody,
        String requestContentType) {
      this(url, etag, lastModified, timeout, timeoutProfile, headOnly, repository, format, trustedHost,
          authorizationHeader, allowedUnsignedRedirectHosts, outboundProxy, accept, requestBody,
          requestContentType, null);
    }

    /** Compatibility constructor retained for callers that specify a custom Accept header. */
    public Request(
        String url,
        String etag,
        Instant lastModified,
        Duration timeout,
        TimeoutProfile timeoutProfile,
        boolean headOnly,
        String repository,
        String format,
        String trustedHost,
        String authorizationHeader,
        Set<String> allowedUnsignedRedirectHosts,
        OutboundProxyConfig outboundProxy,
        String accept) {
      this(url, etag, lastModified, timeout, timeoutProfile, headOnly, repository, format,
          trustedHost, authorizationHeader, allowedUnsignedRedirectHosts, outboundProxy, accept,
          null, null);
    }

    /** Compatibility constructor for callers that do not need a custom Accept header. */
    public Request(
        String url,
        String etag,
        Instant lastModified,
        Duration timeout,
        TimeoutProfile timeoutProfile,
        boolean headOnly,
        String repository,
        String format,
        String trustedHost,
        String authorizationHeader,
        Set<String> allowedUnsignedRedirectHosts,
        OutboundProxyConfig outboundProxy) {
      this(url, etag, lastModified, timeout, timeoutProfile, headOnly, repository, format,
          trustedHost, authorizationHeader, allowedUnsignedRedirectHosts, outboundProxy, null,
          null, null);
    }

    public Request(String url, String etag, Instant lastModified, Duration timeout, boolean headOnly) {
      this(url, etag, lastModified, timeout, TimeoutProfile.DEFAULT, headOnly, null, null, null,
          null, Set.of(), null, null, null, null);
    }

    public Request(
        String url,
        String etag,
        Instant lastModified,
        Duration timeout,
        TimeoutProfile timeoutProfile,
        boolean headOnly,
        String repository,
        String format) {
      this(url, etag, lastModified, timeout, timeoutProfile, headOnly, repository, format, null,
          null, Set.of(), null, null, null, null);
    }

    public Request(
        String url,
        String etag,
        Instant lastModified,
        Duration timeout,
        TimeoutProfile timeoutProfile,
        boolean headOnly,
        String repository,
        String format,
        String trustedHost) {
      this(url, etag, lastModified, timeout, timeoutProfile, headOnly, repository, format,
          trustedHost, null, Set.of(), null, null, null, null);
    }

    public Request {
      redirectPolicy = redirectPolicy == null
          ? com.github.klboke.kkrepo.server.runtime.security.ProxyRedirectPolicy.ALLOWLIST : redirectPolicy;
      if (redirectPolicy == com.github.klboke.kkrepo.server.runtime.security.ProxyRedirectPolicy.PUBLIC_HTTPS
          && (requestBody != null || (outboundProxy != null && outboundProxy.enabled()))) {
        throw new IllegalArgumentException("PUBLIC_HTTPS supports direct content GET/HEAD only");
      }
      timeoutProfile = timeoutProfile == null ? TimeoutProfile.DEFAULT : timeoutProfile;
      String normalizedTrustedHost = normalizeHost(trustedHost);
      trustedHost = normalizedTrustedHost.isBlank() ? null : normalizedTrustedHost;
      allowedUnsignedRedirectHosts = allowedUnsignedRedirectHosts == null
          ? Set.of()
          : allowedUnsignedRedirectHosts.stream()
              .map(Request::normalizeHost)
              .filter(host -> !host.isBlank())
              .collect(java.util.stream.Collectors.toUnmodifiableSet());
      requestBody = requestBody == null ? null : requestBody.clone();
      extraHeaders = extraHeaders == null || extraHeaders.isEmpty()
          ? Map.of()
          : Map.copyOf(extraHeaders);
    }

    public static Request get(String url) {
      return new Request(url, null, null, null, false);
    }

    /** Pins an already authorized URL so every subsequent redirect obeys the allowlist. */
    public Request withRedirectBoundary() {
      return new Request(url, etag, lastModified, timeout, timeoutProfile, headOnly,
          repository, format, URI.create(url).getHost(), authorizationHeader, allowedUnsignedRedirectHosts,
          outboundProxy, accept, requestBody, requestContentType, ntlmCredentials, repositoryOrigin, redirectPolicy, byteRange, extraHeaders);
    }

    /** Authorizes a metadata-selected URL while retaining credentials only for the configured origin. */
    public Request withRepositoryRedirectBoundary(RepositoryRuntime runtime) {
      Request configured = withRepositoryForContent(runtime);
      URI target = URI.create(url);
      if (configured.trustedHost() == null && !runtime.allowsRedirectHost(target.getHost())
          && configured.redirectPolicy() != com.github.klboke.kkrepo.server.runtime.security.ProxyRedirectPolicy.PUBLIC_HTTPS) {
        throw new SecurityValidationException("remote URL host is not allowed: " + target.getHost());
      }
      RepositoryOrigin origin = new RepositoryOrigin(URI.create(runtime.proxyRemoteUrl()),
          remoteAuthorizationHeader(runtime), runtime.ntlmCredentials());
      return new Request(url, etag, lastModified, configured.timeout, timeoutProfile, headOnly,
          configured.repository(), configured.format(), target.getHost(), configured.authorizationHeader(),
          configured.allowedUnsignedRedirectHosts(), configured.outboundProxy(), accept, requestBody,
          requestContentType, configured.ntlmCredentials(), origin, configured.redirectPolicy(), byteRange, extraHeaders);
    }

    public Request withByteRange(String range, String ifRange) {
      return new Request(url, null, null, timeout, timeoutProfile, headOnly,
          repository, format, trustedHost, authorizationHeader, allowedUnsignedRedirectHosts,
          outboundProxy, accept, requestBody, requestContentType, ntlmCredentials, repositoryOrigin,
          redirectPolicy, new ByteRange(range, ifRange), extraHeaders);
    }

    public Request withConditional(String etag, Instant lastModified) {
      return new Request(url, etag, lastModified, timeout, timeoutProfile, headOnly,
          repository, format, trustedHost, authorizationHeader, allowedUnsignedRedirectHosts,
          outboundProxy, accept, requestBody, requestContentType, ntlmCredentials, repositoryOrigin, redirectPolicy, byteRange, extraHeaders);
    }

    public Request withTimeoutProfile(TimeoutProfile timeoutProfile) {
      return new Request(url, etag, lastModified, timeout, timeoutProfile, headOnly,
          repository, format, trustedHost, authorizationHeader, allowedUnsignedRedirectHosts,
          outboundProxy, accept, requestBody, requestContentType, ntlmCredentials, repositoryOrigin, redirectPolicy, byteRange, extraHeaders);
    }

    public Request withAccept(String accept) {
      return new Request(url, etag, lastModified, timeout, timeoutProfile, headOnly,
          repository, format, trustedHost, authorizationHeader, allowedUnsignedRedirectHosts,
          outboundProxy, accept, requestBody, requestContentType, ntlmCredentials, repositoryOrigin, redirectPolicy, byteRange, extraHeaders);
    }

    /** Creates a read-only POST request, used by Hub paths-info. */
    public Request withBody(String contentType, byte[] body) {
      if (body == null) throw new IllegalArgumentException("Request body is required");
      if (redirectPolicy == com.github.klboke.kkrepo.server.runtime.security.ProxyRedirectPolicy.PUBLIC_HTTPS
          && repositoryOrigin != null && !isRepositoryOrigin(URI.create(url))
          && !RedirectHosts.matches(allowedUnsignedRedirectHosts, URI.create(url).getHost())) {
        throw new SecurityValidationException("POST URL is outside the strict repository redirect boundary");
      }
      return new Request(url, etag, lastModified, timeout, timeoutProfile, false,
          repository, format, trustedHost, authorizationHeader, allowedUnsignedRedirectHosts,
          outboundProxy, accept, body, contentType, ntlmCredentials, repositoryOrigin,
          null, byteRange, extraHeaders);
    }

    /** Adds caller-supplied request headers; the standard transport headers always win. */
    public Request withExtraHeaders(Map<String, String> headers) {
      java.util.Map<String, String> merged = new java.util.LinkedHashMap<>(extraHeaders);
      if (headers != null) {
        headers.forEach((name, value) -> {
          if (name != null && value != null && !value.isBlank()) {
            merged.put(name, value);
          }
        });
      }
      return new Request(url, etag, lastModified, timeout, timeoutProfile, headOnly,
          repository, format, trustedHost, authorizationHeader, allowedUnsignedRedirectHosts,
          outboundProxy, accept, requestBody, requestContentType, ntlmCredentials, repositoryOrigin,
          redirectPolicy, byteRange, merged);
    }

    /** Explicitly retains exact/domain rules for authentication and discovery GET requests. */
    public Request withRepositoryForAuthentication(RepositoryRuntime runtime) {
      return withRepository(runtime);
    }

    public Request withRepository(RepositoryRuntime runtime) {
      return withRepository(runtime, true);
    }

    public Request withRepository(RepositoryRuntime runtime, boolean includeAuthorization) {
      return configureRepository(runtime, includeAuthorization, false);
    }

    /** Only content-download call sites can opt into the standalone star transport. */
    public Request withRepositoryForContent(RepositoryRuntime runtime) {
      return withRepositoryForContent(runtime, true);
    }

    public Request withRepositoryForContent(RepositoryRuntime runtime, boolean includeAuthorization) {
      return configureRepository(runtime, includeAuthorization, true);
    }

    private Duration repositoryTimeout(RepositoryRuntime runtime) {
      return timeout == null && runtime != null && runtime.proxyTimeoutSeconds() != null
          ? Duration.ofSeconds(runtime.proxyTimeoutSeconds()) : timeout;
    }

    private Request configureRepository(RepositoryRuntime runtime, boolean includeAuthorization, boolean content) {
      String trusted = trustedRemoteHost(url, runtime);
      return new Request(
          url,
          etag,
          lastModified,
          repositoryTimeout(runtime),
          timeoutProfile,
          headOnly,
          runtime == null ? null : runtime.name(),
          runtime == null || runtime.format() == null ? null : runtime.format().name(),
          trusted,
          includeAuthorization && trusted != null ? remoteAuthorizationHeader(runtime) : null,
          runtime == null ? Set.of() : runtime.strictRedirectHosts(),
          runtime == null ? null : runtime.outboundProxy(),
          accept,
          requestBody,
          requestContentType,
          includeAuthorization && trusted != null ? runtime.ntlmCredentials() : null, null,
          content && runtime != null && requestBody == null ? runtime.contentRedirectPolicy() : null, byteRange, extraHeaders);
    }

    public Request withRepositoryAllowingUnsignedRedirects(
        RepositoryRuntime runtime,
        boolean includeAuthorization) {
      return withRepositoryAllowingUnsignedRedirects(runtime, includeAuthorization, Set.of());
    }

    public Request withRepositoryAllowingUnsignedRedirects(
        RepositoryRuntime runtime,
        boolean includeAuthorization,
        Set<String> allowedUnsignedRedirectHosts) {
      String trusted = trustedRemoteHost(url, runtime);
      return new Request(
          url,
          etag,
          lastModified,
          repositoryTimeout(runtime),
          timeoutProfile,
          headOnly,
          runtime == null ? null : runtime.name(),
          runtime == null || runtime.format() == null ? null : runtime.format().name(),
          trusted,
          includeAuthorization && trusted != null ? remoteAuthorizationHeader(runtime) : null,
          runtime == null
              ? allowedUnsignedRedirectHosts
              : runtime.allowedRedirectHostsWith(allowedUnsignedRedirectHosts),
          runtime == null ? null : runtime.outboundProxy(),
          accept,
          requestBody,
          requestContentType,
          includeAuthorization && trusted != null ? runtime.ntlmCredentials() : null, null,
          runtime != null && requestBody == null ? runtime.contentRedirectPolicy() : null, byteRange, extraHeaders);
    }

    public String method() {
      return requestBody != null ? "POST" : headOnly ? "HEAD" : "GET";
    }

    OutboundRequestPolicy.ResolvedHttpTarget resolvedTarget(
        OutboundRequestPolicy policy, String purpose) {
      boolean proxyResolvesDns = OutboundProxyConfig.forTarget(outboundProxy, url) != null;
      OutboundRequestPolicy.ResolvedHttpTarget target =
          redirectPolicy == com.github.klboke.kkrepo.server.runtime.security.ProxyRedirectPolicy.PUBLIC_HTTPS
              ? policy.resolvePublicHttpsTarget(url, purpose)
              : policy.resolveHttpTarget(url, purpose, proxyResolvesDns);
      if (trustedHost != null && !normalizeHost(target.uri().getHost()).equals(trustedHost)) {
        throw new SecurityValidationException(purpose + " URL host must remain " + trustedHost);
      }
      return target;
    }

    java.net.URI validatedUri(OutboundRequestPolicy policy, String purpose) {
      return resolvedTarget(policy, purpose).uri();
    }

    String authorizationHeaderForRedirect(URI current, URI redirected) {
      if (isRepositoryOrigin(redirected)) return repositoryOrigin.authorizationHeader();
      if (sameOrigin(current, redirected)) {
        return authorizationHeader;
      }
      if (trustedHost != null || (authorizationHeader != null && !authorizationHeader.isBlank())) {
        ensureUnsignedRedirectAllowed(redirected);
      }
      return null;
    }

    String trustedHostForRedirect(URI current, URI redirected) {
      if (isRepositoryOrigin(redirected)) return normalizeHost(redirected.getHost());
      if (sameOrigin(current, redirected)) {
        return trustedHost;
      }
      if (trustedHost == null) {
        return null;
      }
      ensureUnsignedRedirectAllowed(redirected);
      return normalizeHost(redirected.getHost());
    }

    NtlmCredentials ntlmCredentialsForRedirect(URI current, URI redirected) {
      if (isRepositoryOrigin(redirected)) return repositoryOrigin.ntlmCredentials();
      return sameOrigin(current, redirected) ? ntlmCredentials : null;
    }

    private boolean isRepositoryOrigin(URI target) {
      // Reuse the configured origin policy, including only its existing safe HTTP-to-HTTPS upgrade.
      return repositoryOrigin != null && sameOrigin(repositoryOrigin.uri(), target);
    }

    public record RepositoryOrigin(URI uri, String authorizationHeader, NtlmCredentials ntlmCredentials) {
      @Override public String toString() { return "RepositoryOrigin[redacted]"; }
    }

    private void ensureUnsignedRedirectAllowed(URI redirected) {
      if (redirectPolicy == com.github.klboke.kkrepo.server.runtime.security.ProxyRedirectPolicy.PUBLIC_HTTPS) {
        if (!"https".equalsIgnoreCase(redirected.getScheme())) {
          throw new SecurityValidationException("PUBLIC_HTTPS redirect must remain https");
        }
        return; // resolvedTarget validates and pins the destination before connection.
      }
      String host = normalizeHost(redirected == null ? null : redirected.getHost());
      if (!host.isBlank()
          && (RedirectHosts.matches(allowedUnsignedRedirectHosts, host)
              || allowedUnsignedRedirectHosts.contains("*"))) {
        return;
      }
      throw new SecurityValidationException("remote redirect URL host is not allowed: " + host);
    }

    private static String trustedRemoteHost(String url, RepositoryRuntime runtime) {
      if (runtime == null || runtime.proxyRemoteUrl() == null || runtime.proxyRemoteUrl().isBlank()) {
        return null;
      }
      try {
        URI base = URI.create(runtime.proxyRemoteUrl());
        URI request = URI.create(url);
        if (sameOrigin(base, request)) {
          return base.getHost();
        }
      } catch (RuntimeException ignored) {
        return null;
      }
      return null;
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

    private static boolean sameOrigin(URI a, URI b) {
      if (a == null || b == null
          || a.getScheme() == null || b.getScheme() == null
          || a.getHost() == null || b.getHost() == null) {
        return false;
      }
      if (!a.getHost().equalsIgnoreCase(b.getHost())) {
        return false;
      }
      if (a.getScheme().equalsIgnoreCase(b.getScheme())) {
        return effectivePort(a) == effectivePort(b);
      }
      return isHttpToHttpsUpgrade(a, b);
    }

    private static boolean isHttpToHttpsUpgrade(URI from, URI to) {
      if (!"http".equalsIgnoreCase(from.getScheme())
          || !"https".equalsIgnoreCase(to.getScheme())) {
        return false;
      }
      int fromPort = effectivePort(from);
      int toPort = effectivePort(to);
      return (fromPort == 80 && toPort == 443) || fromPort == toPort;
    }

    private static int effectivePort(URI uri) {
      if (uri.getPort() >= 0) {
        return uri.getPort();
      }
      String scheme = uri.getScheme();
      if ("http".equalsIgnoreCase(scheme)) {
        return 80;
      }
      if ("https".equalsIgnoreCase(scheme)) {
        return 443;
      }
      return -1;
    }

    private static String origin(URI uri) {
      return uri.getScheme() + "://" + uri.getHost() + ":" + effectivePort(uri);
    }

    private static String remoteAuthorizationHeader(RepositoryRuntime runtime) {
      if (runtime == null) {
        return null;
      }
      if (runtime.ntlmCredentials() != null) return null;
      if (runtime.proxyRemoteBearerToken() != null && !runtime.proxyRemoteBearerToken().isBlank()) {
        String prefix = runtime.format() == com.github.klboke.kkrepo.core.RepositoryFormat.OHPM ? "" : "Bearer ";
        return prefix + runtime.proxyRemoteBearerToken().trim();
      }
      if (runtime.proxyRemoteUsername() == null || runtime.proxyRemoteUsername().isBlank()) {
        return null;
      }
      String credentials = runtime.proxyRemoteUsername().trim() + ":"
          + (runtime.proxyRemotePassword() == null ? "" : runtime.proxyRemotePassword());
      return "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
    }
  }

  public static final class Result implements AutoCloseable {
    private final int status;
    private final Map<String, String> headers;
    private final InputStream body;
    private boolean detached;

    public Result(int status, Map<String, String> headers, InputStream body) {
      this.status = status;
      this.headers = headers;
      this.body = body;
    }

    public int status() { return status; }
    public Map<String, String> headers() { return headers; }
    public InputStream body() { return body; }

    /** Transfers ownership to a response stream; closing this result no longer closes that body. */
    public InputStream detachBody() {
      if (detached) throw new IllegalStateException("Upstream body already transferred");
      detached = true;
      return body;
    }

    public String header(String name) {
      for (Map.Entry<String, String> e : headers.entrySet()) {
        if (e.getKey().equalsIgnoreCase(name)) return e.getValue();
      }
      return null;
    }

    public String etag() {
      String raw = header("ETag");
      if (raw == null) return null;
      String stripped = raw.startsWith("W/") ? raw.substring(2) : raw;
      if (stripped.startsWith("\"") && stripped.endsWith("\"") && stripped.length() >= 2) {
        return stripped.substring(1, stripped.length() - 1);
      }
      return stripped;
    }

    public Instant lastModified() {
      String raw = header("Last-Modified");
      if (raw == null) return null;
      try {
        return Instant.from(RFC1123.parse(raw));
      } catch (RuntimeException ignored) {
        return null;
      }
    }

    public String contentType() {
      return header("Content-Type");
    }

    public long contentLength() {
      String raw = header("Content-Length");
      if (raw == null || raw.isBlank()) {
        return 0;
      }
      try {
        return Math.max(0, Long.parseLong(raw.trim()));
      } catch (NumberFormatException ignored) {
        return 0;
      }
    }

    private Result withInheritedHeaders(Map<String, String> inherited) {
      if (inherited == null || inherited.isEmpty()) return this;
      Map<String, String> merged = new LinkedHashMap<>(headers);
      for (Map.Entry<String, String> entry : inherited.entrySet()) {
        String name = entry.getKey();
        if (name != null && (name.equalsIgnoreCase("X-Repo-Commit")
            || name.equalsIgnoreCase("X-Linked-Etag")
            || name.equalsIgnoreCase("X-Linked-Size")
            || name.equalsIgnoreCase("X-Xet-Hash"))) {
          boolean present = merged.keySet().stream().anyMatch(key -> key.equalsIgnoreCase(name));
          if (!present) merged.put(name, entry.getValue());
        }
      }
      return new Result(status, Map.copyOf(merged), body);
    }

    @Override
    public void close() {
      if (body != null && !detached) {
        try { body.close(); } catch (IOException ignored) {}
      }
    }
  }
}
