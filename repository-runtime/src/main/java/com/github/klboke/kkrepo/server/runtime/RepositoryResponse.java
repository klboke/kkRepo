package com.github.klboke.kkrepo.server.runtime;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Lightweight value object used by the facet services to describe the response the controller
 * should emit. Keeps Spring/HTTP concerns out of the service layer so the same code paths can be
 * reused for HEAD vs GET and (later) for internal calls between group members.
 */
public final class RepositoryResponse {
  private final int status;
  private final InputStream body;
  private final BodySupplier bodySupplier;
  private final long contentLength;
  private final String contentType;
  private final String etag;
  private final Instant lastModified;
  private final Map<String, String> headers;
  private final Map<String, Object> internalAttributes;

  private RepositoryResponse(int status, InputStream body, long contentLength, String contentType,
      String etag, Instant lastModified, Map<String, String> headers) {
    this(status, body, null, contentLength, contentType, etag, lastModified, headers,
        new HashMap<>());
  }

  private RepositoryResponse(int status, InputStream body, BodySupplier bodySupplier,
      long contentLength, String contentType, String etag, Instant lastModified,
      Map<String, String> headers) {
    this(status, body, bodySupplier, contentLength, contentType, etag, lastModified, headers,
        new HashMap<>());
  }

  private RepositoryResponse(int status, InputStream body, BodySupplier bodySupplier,
      long contentLength, String contentType, String etag, Instant lastModified,
      Map<String, String> headers, Map<String, Object> internalAttributes) {
    this.status = status;
    this.body = body;
    this.bodySupplier = bodySupplier;
    this.contentLength = contentLength;
    this.contentType = contentType;
    this.etag = etag;
    this.lastModified = lastModified;
    this.headers = headers;
    this.internalAttributes = internalAttributes;
  }

  public static RepositoryResponse ok(InputStream body, long contentLength, String contentType,
      String etag, Instant lastModified) {
    return new RepositoryResponse(200, body, contentLength, contentType, etag, lastModified, new HashMap<>());
  }

  public static RepositoryResponse ok(BodySupplier bodySupplier, long contentLength, String contentType,
      String etag, Instant lastModified) {
    return new RepositoryResponse(200, null, bodySupplier, contentLength, contentType, etag, lastModified, new HashMap<>());
  }

  /** Buffered metadata has the same length and validators on HEAD, without opening a stream. */
  public static RepositoryResponse bytes(
      int status, byte[] bytes, String contentType, String etag, Instant lastModified, boolean headOnly) {
    return new RepositoryResponse(status, headOnly ? null : new ByteArrayInputStream(bytes),
        bytes.length, contentType, etag, lastModified, new HashMap<>());
  }

  public static RepositoryResponse created() {
    return new RepositoryResponse(201, null, 0, null, null, null, new HashMap<>());
  }

  public static RepositoryResponse noBody(int status) {
    return new RepositoryResponse(status, null, 0, null, null, null, new HashMap<>());
  }

  public static RepositoryResponse noBody(int status, long contentLength, String contentType,
      String etag, Instant lastModified) {
    return new RepositoryResponse(status, null, contentLength, contentType, etag, lastModified, new HashMap<>());
  }

  public static RepositoryResponse notModified(String etag, Instant lastModified) {
    return new RepositoryResponse(304, null, 0, null, etag, lastModified, new HashMap<>());
  }

  public RepositoryResponse withStatus(int status) {
    return new RepositoryResponse(
        status, body, bodySupplier, contentLength, contentType, etag, lastModified, headers,
        internalAttributes);
  }

  public RepositoryResponse withHeader(String name, String value) {
    headers.put(name, value);
    return this;
  }

  public RepositoryResponse withEtag(String etag) {
    return new RepositoryResponse(
        status, body, bodySupplier, contentLength, contentType, etag, lastModified, headers,
        internalAttributes);
  }

  public RepositoryResponse withContentType(String contentType) {
    return new RepositoryResponse(
        status, body, bodySupplier, contentLength, contentType, etag, lastModified, headers,
        internalAttributes);
  }

  /** Opens a lazy response body once while preserving streaming and all response metadata. */
  public RepositoryResponse materializeBody() {
    if (body != null || bodySupplier == null) {
      return this;
    }
    return new RepositoryResponse(
        status,
        Objects.requireNonNull(bodySupplier.open(), "Lazy response body supplier returned null"),
        null,
        contentLength,
        contentType,
        etag,
        lastModified,
        headers,
        internalAttributes);
  }

  /** Attaches service-internal context that controllers never expose as HTTP headers. */
  public RepositoryResponse withInternalAttribute(String name, Object value) {
    if (value == null) {
      internalAttributes.remove(name);
    } else {
      internalAttributes.put(name, value);
    }
    return this;
  }

  public Object internalAttribute(String name) {
    return internalAttributes.get(name);
  }

  /** Closes an eagerly opened body without invoking a lazy body supplier. */
  public void closeBodyIfOpen() {
    if (body == null) {
      return;
    }
    try {
      body.close();
    } catch (IOException ignored) {
    }
  }

  public int status() { return status; }
  public boolean hasBody() { return body != null || bodySupplier != null; }
  public InputStream body() { return body != null || bodySupplier == null ? body : bodySupplier.open(); }
  public long contentLength() { return contentLength; }
  public String contentType() { return contentType; }
  public String etag() { return etag; }
  public Instant lastModified() { return lastModified; }
  public Map<String, String> headers() { return headers; }

  @FunctionalInterface
  public interface BodySupplier {
    InputStream open();
  }
}
