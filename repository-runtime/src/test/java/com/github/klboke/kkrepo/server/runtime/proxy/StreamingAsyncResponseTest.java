package com.github.klboke.kkrepo.server.runtime.proxy;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.async.CloseableHttpAsyncClient;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.EntityDetails;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.message.BasicHttpRequest;
import org.apache.hc.core5.http.message.BasicHttpResponse;
import org.apache.hc.core5.http.nio.AsyncResponseConsumer;
import org.apache.hc.core5.util.Timeout;
import org.junit.jupiter.api.Test;

@org.junit.jupiter.api.Timeout(10)
class StreamingAsyncResponseTest {
  private final CompletableFuture<Void> exchange = new CompletableFuture<>();
  private AsyncResponseConsumer<Void> consumer;

  @Test
  void waitsOnlyForHeadersAndCancelsAnAbandonedDownload() throws Exception {
    try (var response = open(200, 1000000, true, 5000)) {
      consumer.consume(ByteBuffer.wrap(new byte[] {1, 2, 3}));
      var stream = response.getEntity().getContent();
      assertEquals(3, stream.available());
      assertEquals(1, stream.read());
      assertFalse(exchange.isDone());
    }
    assertTrue(exchange.isCancelled());
  }

  @Test
  void bodyFailureReachesAReaderWithoutWaitingForTheReadTimeout() throws Exception {
    try (var response = open(200, 100, true, 30000)) {
      var stream = response.getEntity().getContent();
      var reader = new java.util.concurrent.FutureTask<>(() -> stream.read(new byte[100]));
      Thread.ofVirtual().start(reader);
      var reset = new IOException("stream reset");
      consumer.failed(reset);
      var failure = assertThrows(ExecutionException.class, () -> reader.get(3, TimeUnit.SECONDS));
      assertSame(reset, failure.getCause());
      assertSame(reset, assertThrows(IOException.class, () -> stream.read()));
    }
  }

  @Test
  void upstreamReadersKeepTheOriginalFailureForRetry() throws Exception {
    try (var response = open(200, 100, true, 5000)) {
      var stream = response.getEntity().getContent();
      var input = UpstreamBodyReadException.wrap(stream);
      var reset = new IOException("stream reset");
      consumer.failed(reset);
      assertSame(reset, assertThrows(UpstreamBodyReadException.class, () -> input.read()).ioCause());
      assertSame(reset, assertThrows(UpstreamBodyReadException.class, () -> input.read(new byte[8])).ioCause());
      assertSame(reset, assertThrows(UpstreamBodyReadException.class, () -> input.read(new byte[8], 1, 2)).ioCause());
      assertSame(reset, assertThrows(UpstreamBodyReadException.class,
          () -> UpstreamBodyReadException.readAllBytes(stream)).ioCause());
    }
  }

  @Test
  void headerTimeoutReleasesTheExchange() throws Exception {
    assertThrows(SocketTimeoutException.class, () -> open(0, 0, false, 50));
    assertTrue(exchange.isCancelled());
  }

  @Test
  void interruptWhileWaitingForHeadersCancelsAndPreservesInterrupt() {
    try {
      Thread.currentThread().interrupt();
      assertThrows(InterruptedIOException.class, () -> open(0, 0, false, 30000));
      assertTrue(Thread.currentThread().isInterrupted());
      assertTrue(exchange.isCancelled());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void cancellationWakesTheReader() throws Exception {
    try (var response = open(200, 100, true, 30000)) {
      exchange.cancel(true);
      var error = assertThrows(IOException.class, () -> response.getEntity().getContent().read());
      assertTrue(error.getMessage().contains("cancelled"));
    }
  }

  @Test
  void stalledBodyTimesOutAfterHeaders() throws Exception {
    try (var response = open(200, 10, true, 50)) {
      assertThrows(InterruptedIOException.class, () -> response.getEntity().getContent().read());
    }
    assertTrue(exchange.isCancelled());
  }

  @Test
  void rejectsEarlyEofWithoutPublishingTruncatedData() throws Exception {
    try (var response = open(200, 4, true, 1000)) {
      consumer.consume(ByteBuffer.wrap(new byte[] {1, 2}));
      consumer.streamEnd(List.of());
      var failure = assertThrows(IOException.class, () -> response.getEntity().getContent().readAllBytes());
      assertTrue(failure.getMessage().contains("shorter than Content-Length"));
    }
  }

  @Test
  void rejectsExcessData() throws Exception {
    try (var response = open(200, 2, true, 1000)) {
      assertThrows(IOException.class, () -> consumer.consume(ByteBuffer.wrap(new byte[3])));
    }
  }

  @Test
  void notModifiedCanAdvertiseTheRepresentationLengthWithoutABody() throws Exception {
    try (var response = open(304, 1234, false, 1000)) {
      assertEquals("1234", response.getFirstHeader("Content-Length").getValue());
      assertNull(response.getEntity());
    }
  }

  @Test
  void earlyHintsDoNotReplaceTheFinalResponse() throws Exception {
    var hints = new BasicHttpResponse(103);
    hints.setHeader("Link", "</index>; rel=preload");
    try (var response = open(200, 3, true, 5000, hints)) {
      assertEquals(200, response.getCode());
      assertFalse(response.containsHeader("Link"));
      consumer.consume(ByteBuffer.wrap(new byte[] {1, 2, 3}));
      consumer.streamEnd(List.of());
      assertArrayEquals(new byte[] {1, 2, 3}, response.getEntity().getContent().readAllBytes());
    }
  }

  @SuppressWarnings("unchecked")
  private ClassicHttpResponse open(int status, int length, boolean body, int timeout,
      BasicHttpResponse... interim) throws Exception {
    var client = mock(CloseableHttpAsyncClient.class);
    var target = new HttpHost("https", "example.invalid", 443);
    var context = HttpClientContext.create();
    context.setRequestConfig(RequestConfig.custom()
        .setResponseTimeout(Timeout.ofMilliseconds(timeout)).build());
    when(client.execute(eq(target), any(), any(), isNull(), same(context), any()))
        .thenAnswer(call -> {
          consumer = call.getArgument(2);
          FutureCallback<Void> callback = call.getArgument(5);
          exchange.whenComplete((ignored, cause) -> {
            if (exchange.isCancelled()) callback.cancelled();
          });
          for (var hints : interim) consumer.informationResponse(hints, context);
          if (status != 0) {
            var head = new BasicHttpResponse(status);
            head.setHeader("Content-Length", length);
            consumer.consumeResponse(head, body ? mock(EntityDetails.class) : null, context,
                mock(FutureCallback.class));
          }
          return exchange;
        });
    return StreamingAsyncResponse.open(client, target, new BasicHttpRequest("GET", "/"), context);
  }
}
