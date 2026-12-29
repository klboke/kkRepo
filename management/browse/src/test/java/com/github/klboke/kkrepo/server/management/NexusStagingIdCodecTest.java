package com.github.klboke.kkrepo.server.management;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class NexusStagingIdCodecTest {
  private final NexusStagingIdCodec codec = new NexusStagingIdCodec();

  @Test
  void roundTripsStagedAssets() {
    String id = codec.encodeAsset(7, 42);
    assertTrue(codec.isStagingId(id));
    assertEquals(new NexusStagingIdCodec.DecodedAsset(7, 42), codec.decodeAsset(id));
    assertThrows(NexusStagingIdCodec.InvalidStagingIdException.class,
        () -> codec.decodeAsset("not-an-id"));
    assertFalse(codec.isStagingId("not-an-id"));
  }

  @Test
  void roundTripsStagedComponents() {
    String id = codec.encodeComponent(7, 3, "acme", "demo", "1.0.0", "raw");
    assertTrue(codec.isStagingId(id));
    var decoded = codec.decodeComponent(id);
    assertEquals(7, decoded.sessionId());
    assertEquals(3, decoded.repositoryId());
    assertEquals(NexusStagingIdCodec.componentIdentity("acme", "demo", "1.0.0", "raw"),
        decoded.identity());
  }

  @Test
  void forgedIdentifiersAreInvalidInsteadOfFailingTheRequest() {
    // Well-formed payloads whose numbers overflow a long or are not positive.
    for (String number : new String[] {"f".repeat(16), "0".repeat(16)}) {
      assertThrows(NexusStagingIdCodec.InvalidStagingIdException.class,
          () -> codec.decodeAsset(encode("sa:" + number + ":" + "0".repeat(15) + "1")));
      assertThrows(NexusStagingIdCodec.InvalidStagingIdException.class,
          () -> codec.decodeComponent(encode(
              "sc:" + "0".repeat(15) + "1:" + number + ":" + "a".repeat(32))));
    }
    // A staged asset id is not a component id, and the reverse.
    assertThrows(NexusStagingIdCodec.InvalidStagingIdException.class,
        () -> codec.decodeComponent(codec.encodeAsset(7, 42)));
    assertThrows(NexusStagingIdCodec.InvalidStagingIdException.class,
        () -> codec.decodeAsset(codec.encodeComponent(7, 3, null, "demo", null, "raw")));
    assertFalse(codec.isStagingId(null));
    assertFalse(codec.isStagingId("a".repeat(600)));
    // Padding is accepted by the decoder but is not the canonical form handed out by the API.
    assertFalse(codec.isStagingId(java.util.Base64.getUrlEncoder().encodeToString(
        "sa:x".getBytes(java.nio.charset.StandardCharsets.UTF_8))));
  }

  @Test
  void onlyPersistedRowsGetAnIdentifier() {
    assertThrows(IllegalArgumentException.class, () -> codec.encodeAsset(0, 1));
    assertThrows(IllegalArgumentException.class, () -> codec.encodeAsset(1, 0));
    assertThrows(IllegalArgumentException.class,
        () -> codec.encodeComponent(1, 0, null, "demo", null, "raw"));
  }

  private static String encode(String payload) {
    return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
        payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }
}
