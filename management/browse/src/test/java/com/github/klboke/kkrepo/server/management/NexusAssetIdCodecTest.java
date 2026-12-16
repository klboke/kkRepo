package com.github.klboke.kkrepo.server.management;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.klboke.kkrepo.server.management.NexusAssetIdCodec.InvalidAssetIdException;
import com.github.klboke.kkrepo.server.management.NexusAssetIdCodec.InvalidContinuationTokenException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class NexusAssetIdCodecTest {
  private final NexusAssetIdCodec codec = new NexusAssetIdCodec();

  @Test
  void assetIdRoundTripsWithoutNodeLocalState() {
    String encoded = codec.encodeAssetId("raw-hosted", 42L);

    assertEquals(
        new NexusAssetIdCodec.DecodedAssetId("raw-hosted", 42L),
        new NexusAssetIdCodec().decodeAssetId(encoded));
  }

  @Test
  void malformedAndNonCanonicalAssetIdsAreRejected() {
    assertThrows(InvalidAssetIdException.class, () -> codec.decodeAssetId("not-an-id"));
    assertThrows(InvalidAssetIdException.class, () -> codec.decodeAssetId(base64("repo:2a")));
    assertThrows(InvalidAssetIdException.class,
        () -> codec.decodeAssetId(base64("repo:ffffffffffffffffffffffffffffffff")));
    assertThrows(InvalidAssetIdException.class,
        () -> codec.decodeAssetId(codec.encodeAssetId("repo", 1L) + "="));
  }

  @Test
  void continuationRoundTripsAndRejectsAssetIds() {
    String encoded = codec.encodeContinuation(7L, 99L);

    assertEquals(
        new NexusAssetIdCodec.DecodedContinuation(7L, 99L),
        new NexusAssetIdCodec().decodeContinuation(encoded));
    assertThrows(InvalidContinuationTokenException.class,
        () -> codec.decodeContinuation(codec.encodeAssetId("repo", 99L)));
  }

  @Test
  void encodersRejectInvalidRepositoryAndNumericInputs() {
    assertThrows(IllegalArgumentException.class, () -> codec.encodeAssetId(null, 1L));
    assertThrows(IllegalArgumentException.class, () -> codec.encodeAssetId("", 1L));
    assertThrows(IllegalArgumentException.class, () -> codec.encodeAssetId("invalid/name", 1L));
    assertThrows(IllegalArgumentException.class, () -> codec.encodeAssetId("repo", 0L));
    assertThrows(IllegalArgumentException.class, () -> codec.encodeContinuation(0L, 1L));
    assertThrows(IllegalArgumentException.class, () -> codec.encodeContinuation(1L, 0L));
  }

  @Test
  void decodersRejectEmptyOversizedZeroAndOverflowingIdentifiers() {
    assertThrows(InvalidAssetIdException.class, () -> codec.decodeAssetId(null));
    assertThrows(InvalidAssetIdException.class, () -> codec.decodeAssetId(" "));
    assertThrows(InvalidAssetIdException.class, () -> codec.decodeAssetId("x".repeat(513)));
    assertThrows(InvalidAssetIdException.class,
        () -> codec.decodeAssetId(base64("repo:00000000000000000000000000000000")));
    assertThrows(InvalidContinuationTokenException.class,
        () -> codec.decodeContinuation(base64("v1:0000000000000000:0000000000000001")));
    assertThrows(InvalidContinuationTokenException.class,
        () -> codec.decodeContinuation(base64("v1:8000000000000000:0000000000000001")));
  }

  @Test
  void componentIdsAndContinuationsCannotBeConfusedWithAssetOnes() {
    String componentId = codec.encodeComponentId("maven-releases", 42L);
    assertEquals(base64("maven-releases:component:" + "0".repeat(30) + "2a"), componentId);
    assertThrows(InvalidAssetIdException.class, () -> codec.decodeAssetId(componentId));
    assertThrows(IllegalArgumentException.class, () -> codec.encodeComponentId("invalid/name", 1L));
    assertThrows(IllegalArgumentException.class, () -> codec.encodeComponentId("repo", 0L));

    String continuation = codec.encodeComponentContinuation(7L, 0L);
    assertEquals(
        new NexusAssetIdCodec.DecodedComponentContinuation(7L, 0L),
        new NexusAssetIdCodec().decodeComponentContinuation(continuation));
    assertEquals(
        new NexusAssetIdCodec.DecodedComponentContinuation(7L, 99L),
        codec.decodeComponentContinuation(codec.encodeComponentContinuation(7L, 99L)));
    assertThrows(InvalidContinuationTokenException.class,
        () -> codec.decodeContinuation(continuation));
    assertThrows(InvalidContinuationTokenException.class,
        () -> codec.decodeComponentContinuation(codec.encodeContinuation(7L, 99L)));
    assertThrows(InvalidContinuationTokenException.class,
        () -> codec.decodeComponentContinuation(base64("c1:0000000000000000:0000000000000001")));
    assertThrows(InvalidContinuationTokenException.class,
        () -> codec.decodeComponentContinuation(base64("c1:0000000000000001:8000000000000000")));
    assertThrows(InvalidContinuationTokenException.class,
        () -> codec.decodeComponentContinuation(null));
    assertThrows(IllegalArgumentException.class, () -> codec.encodeComponentContinuation(0L, 1L));
    assertThrows(IllegalArgumentException.class, () -> codec.encodeComponentContinuation(1L, -1L));
  }

  @Test
  void assetSearchContinuationsAreDistinctFromOtherTokens() {
    String token = codec.encodeAssetSearchContinuation(7L, 42L, 0L);
    assertEquals(base64("s1:0000000000000007:000000000000002a:0000000000000000"), token);
    assertEquals(
        new NexusAssetIdCodec.DecodedAssetSearchContinuation(7L, 42L, 0L),
        codec.decodeAssetSearchContinuation(token));
    assertEquals(
        new NexusAssetIdCodec.DecodedAssetSearchContinuation(7L, 42L, 99L),
        codec.decodeAssetSearchContinuation(codec.encodeAssetSearchContinuation(7L, 42L, 99L)));
    assertThrows(InvalidContinuationTokenException.class, () -> codec.decodeContinuation(token));
    assertThrows(InvalidContinuationTokenException.class, () -> codec.decodeComponentContinuation(token));
    assertThrows(InvalidContinuationTokenException.class,
        () -> codec.decodeAssetSearchContinuation(codec.encodeContinuation(7L, 99L)));
    assertThrows(InvalidContinuationTokenException.class,
        () -> codec.decodeAssetSearchContinuation(codec.encodeComponentContinuation(7L, 99L)));
    assertThrows(InvalidContinuationTokenException.class, () -> codec.decodeAssetSearchContinuation(
        base64("s1:0000000000000007:0000000000000000:0000000000000001")));
    assertThrows(IllegalArgumentException.class, () -> codec.encodeAssetSearchContinuation(7L, 0L, 1L));
    assertThrows(IllegalArgumentException.class, () -> codec.encodeAssetSearchContinuation(7L, 1L, -1L));
  }

  @Test
  void publicExceptionTypesPreserveMessages() {
    assertEquals("asset", new InvalidAssetIdException("asset").getMessage());
    assertEquals("continuation",
        new InvalidContinuationTokenException("continuation").getMessage());
  }

  private static String base64(String value) {
    return Base64.getUrlEncoder().withoutPadding()
        .encodeToString(value.getBytes(StandardCharsets.UTF_8));
  }
}
