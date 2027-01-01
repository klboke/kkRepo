package com.github.klboke.kkrepo.server.runtime.proxy;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;
import org.apache.hc.client5.http.impl.async.CloseableHttpAsyncClient;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.EntityDetails;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.HttpRequest;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.impl.DefaultContentLengthStrategy;
import org.apache.hc.core5.http.io.entity.InputStreamEntity;
import org.apache.hc.core5.http.io.support.ClassicResponseBuilder;
import org.apache.hc.core5.http.message.MessageSupport;
import org.apache.hc.core5.http.nio.AsyncResponseConsumer;
import org.apache.hc.core5.http.nio.CapacityChannel;
import org.apache.hc.core5.http.nio.support.BasicRequestProducer;
import org.apache.hc.core5.http.nio.support.classic.SharedInputBuffer;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.util.Timeout;

/**
 * Exposes the response as soon as headers arrive. HttpCore's buffer returns flow-control
 * capacity as the caller reads. On failure we must also wake a reader already waiting for
 * data, and on early close cancel the exchange without draining the rest of the artifact.
 */
final class StreamingAsyncResponse extends InputStream
    implements AsyncResponseConsumer<Void>, FutureCallback<Void> {
  private final CompletableFuture<ClassicHttpResponse> headers = new CompletableFuture<>();
  private final SharedInputBuffer buffer = new SharedInputBuffer(16 * 1024);
  private final Timeout timeout;
  private final String method;
  private long remaining;
  private Future<Void> exchange;
  private FutureCallback<Void> completion;
  private volatile IOException failure;

  private StreamingAsyncResponse(String method, Timeout timeout) {
    this.method = method;
    this.timeout = timeout;
  }

  static ClassicHttpResponse open(CloseableHttpAsyncClient client, HttpHost pinned,
      HttpRequest request, HttpClientContext context) throws IOException {
    Timeout timeout = context.getRequestConfigOrDefault().getResponseTimeout();
    var response = new StreamingAsyncResponse(request.getMethod(), timeout);
    response.exchange = client.execute(pinned, new BasicRequestProducer(request, null),
        response, null, context, response);
    try {
      return response.headers.get(timeout.getDuration(), timeout.getTimeUnit());
    } catch (InterruptedException e) {
      response.close();
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("Interrupted waiting for upstream response");
    } catch (TimeoutException e) {
      response.close();
      throw new SocketTimeoutException("Timed out waiting for upstream response");
    } catch (ExecutionException e) {
      throw asIOException(e.getCause());
    }
  }

  @Override
  public void consumeResponse(HttpResponse head, EntityDetails entity, HttpContext context,
      FutureCallback<Void> resultCallback) throws IOException, HttpException {
    var response = ClassicResponseBuilder.copy(head);
    // HTTP/2 reports an unknown entity length even with Content-Length. Do not expose
    // a truncated artifact as a successful EOF. HEAD and 304 can advertise a GET length.
    remaining = MessageSupport.canResponseHaveBody(method, head)
        ? DefaultContentLengthStrategy.INSTANCE.determineLength(head) : 0;
    completion = resultCallback;
    if (entity == null) {
      streamEnd(List.of());
    } else {
      response.setEntity(new InputStreamEntity(this, remaining, null));
    }
    headers.complete(response.build());
  }

  @Override
  public void updateCapacity(CapacityChannel channel) throws IOException {
    buffer.updateCapacity(channel);
  }

  @Override
  public void consume(ByteBuffer data) throws IOException {
    if (remaining >= 0) {
      if (data.remaining() > remaining) throw new IOException("Upstream body exceeds Content-Length");
      remaining -= data.remaining();
    }
    buffer.fill(data);
  }

  @Override
  public void streamEnd(List<? extends Header> trailers) {
    if (remaining > 0) {
      // At END_STREAM the transport can already consider the exchange complete.
      // Wake the reader ourselves instead of relying on a later error callback.
      IOException truncated = new IOException("Upstream body is shorter than Content-Length");
      failed(truncated);
      completion.failed(truncated);
      return;
    }
    buffer.markEndStream();
    completion.completed(null);
  }

  @Override
  public void failed(Exception cause) {
    failure = asIOException(cause);
    headers.completeExceptionally(failure);
    buffer.abort();
  }

  @Override
  public void cancelled() {
    failed(new IOException("Upstream request cancelled"));
  }

  private static IOException asIOException(Throwable cause) {
    return cause instanceof IOException io ? io : new IOException("Upstream request failed", cause);
  }

  @Override
  public int read() throws IOException {
    try {
      return buffer.read(timeout);
    } catch (InterruptedIOException e) {
      throw failure == null ? e : failure;
    }
  }

  @Override
  public int read(byte[] bytes, int offset, int length) throws IOException {
    try {
      return buffer.read(bytes, offset, length, timeout);
    } catch (InterruptedIOException e) {
      throw failure == null ? e : failure;
    }
  }

  @Override
  public int available() {
    return buffer.length();
  }

  @Override
  public void close() {
    exchange.cancel(true);
  }

  @Override public void completed(Void ignored) {}
  @Override public void informationResponse(HttpResponse response, HttpContext context) {}
  @Override public void releaseResources() {} // A completed response can still have unread bytes.
}
