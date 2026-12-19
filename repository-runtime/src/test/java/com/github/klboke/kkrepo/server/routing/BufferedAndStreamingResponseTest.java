package com.github.klboke.kkrepo.server.routing;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;

class BufferedAndStreamingResponseTest {
  private static final byte[] CONTENT = {0, 1, 2, 3};

  @Test
  void bufferedMetadataKeepsStatusLengthAndValidatorsForHeadAndGet() throws IOException {
    for (byte[] bytes : new byte[][] {CONTENT, new byte[0]}) {
      for (boolean head : new boolean[] {false, true}) {
        var response = RepositoryResponse.bytes(501, bytes, "application/json", "abc", Instant.EPOCH, head);
        assertEquals(501, response.status());
        assertEquals(bytes.length, response.contentLength());
        assertEquals("application/json", response.contentType());
        assertEquals("abc", response.etag());
        assertEquals(Instant.EPOCH, response.lastModified());
        if (head) {
          assertFalse(response.hasBody());
          assertNull(response.body());
        } else {
          assertTrue(response.hasBody());
          assertArrayEquals(bytes, response.body().readAllBytes());
        }
      }
    }
  }

  @Test
  void acceptedHandoffLeavesStreamAndHeadersWithHost() throws IOException {
    var request = new MockHttpServletRequest();
    var headers = new HttpHeaders();
    try (var input = new TrackedStream()) {
      var response = RepositoryRouteSupport.streamOrHandoff(request, 206, headers, input,
          (req, status, fields, body) -> {
            assertSame(input, body);
            assertSame(request, req);
            assertSame(headers, fields);
            assertEquals(206, status);
            fields.setContentLength(4);
            return true;
          });
      assertEquals(206, response.getStatusCode().value());
      assertEquals(4, response.getHeaders().getContentLength());
      assertNull(response.getBody());
      assertEquals(0, input.closes);
      assertEquals(4, input.available());
    }
  }

  @Test
  void declinedHandoffStreamsLazilyAndClosesTheInputOnce() throws IOException {
    var headers = new HttpHeaders();
    headers.set(HttpHeaders.CONTENT_RANGE, "bytes 0-3/7");
    var input = new TrackedStream();
    var response = RepositoryRouteSupport.streamOrHandoff(
        new MockHttpServletRequest(), 206, headers, input, (req, status, fields, body) -> false);
    assertEquals(206, response.getStatusCode().value());
    assertEquals("bytes 0-3/7", response.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE));
    assertEquals(0, input.closes);
    assertEquals(4, input.available());
    var output = new ByteArrayOutputStream();
    response.getBody().writeTo(output);
    assertArrayEquals(CONTENT, output.toByteArray());
    assertEquals(1, input.closes);
  }

  @Test
  void failedWriteClosesTheInputWhenHandoffIsAbsent() {
    var input = new TrackedStream();
    var response = RepositoryRouteSupport.streamOrHandoff(
        new MockHttpServletRequest(), 200, new HttpHeaders(), input, null);
    var failure = new IOException("disconnected");
    OutputStream output = new OutputStream() {
      @Override
      public void write(int value) throws IOException {
        throw failure;
      }
    };
    assertSame(failure, assertThrows(IOException.class, () -> response.getBody().writeTo(output)));
    assertEquals(1, input.closes);
  }

  private static final class TrackedStream extends ByteArrayInputStream {
    private int closes;

    TrackedStream() {
      super(CONTENT);
    }

    @Override
    public void close() throws IOException {
      closes++;
      super.close();
    }
  }
}
