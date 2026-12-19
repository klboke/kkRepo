package com.github.klboke.kkrepo.server.pub;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PubResponsesTest {
  @Test
  void cachedAndFreshJsonUseTheSameHeadersForHeadAndGet() throws Exception {
    var mapper = new ObjectMapper();
    var json = Map.of("name", "demo");
    byte[] data = mapper.writeValueAsBytes(json);
    var head = PubResponses.json(mapper, json, 200, true);
    var cachedHead = PubResponses.jsonBytes(data, 200, null, Instant.EPOCH, true);
    var cached = PubResponses.jsonBytes(data, 200, null, Instant.EPOCH, false);
    assertFalse(head.hasBody());
    assertFalse(cachedHead.hasBody());
    assertEquals(data.length, head.contentLength());
    assertEquals(head.contentLength(), cachedHead.contentLength());
    assertEquals(cached.etag(), cachedHead.etag());
    assertEquals(cached.contentType(), head.contentType());
    assertArrayEquals(data, cached.body().readAllBytes());
  }
}
