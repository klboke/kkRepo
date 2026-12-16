package com.github.klboke.kkrepo.server.management;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/** Stateless opaque identifiers backed by the durable repository and asset database keys. */
@Component
public class NexusAssetIdCodec {
  private static final Pattern REPOSITORY_NAME =
      Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,199}");
  private static final Pattern ASSET_PAYLOAD =
      Pattern.compile("([A-Za-z0-9][A-Za-z0-9_.-]{0,199}):([0-9a-f]{32})");
  private static final Pattern CONTINUATION_PAYLOAD =
      Pattern.compile("v1:([0-9a-f]{16}):([0-9a-f]{16})");
  private static final String COMPONENT_ID_MARKER = ":component:";
  private static final Pattern COMPONENT_CONTINUATION_PAYLOAD =
      Pattern.compile("c1:([0-9a-f]{16}):([0-9a-f]{16})");
  private static final Pattern ASSET_SEARCH_CONTINUATION_PAYLOAD =
      Pattern.compile("s1:([0-9a-f]{16}):([0-9a-f]{16}):([0-9a-f]{16})");
  private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
  private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

  public String encodeAssetId(String repositoryName, long assetId) {
    if (repositoryName == null || !REPOSITORY_NAME.matcher(repositoryName).matches() || assetId <= 0) {
      throw new IllegalArgumentException("Repository name and a positive asset ID are required");
    }
    return encode(repositoryName + ":" + String.format("%032x", assetId));
  }

  public DecodedAssetId decodeAssetId(String encoded) {
    try {
      Matcher matcher = ASSET_PAYLOAD.matcher(decodeCanonical(encoded));
      if (!matcher.matches()) {
        throw new IllegalArgumentException("Invalid payload");
      }
      return new DecodedAssetId(matcher.group(1), positiveLong(matcher.group(2)));
    } catch (IllegalArgumentException e) {
      throw new InvalidAssetIdException("Invalid Nexus asset ID", e);
    }
  }

  public String encodeContinuation(long repositoryId, long lastAssetId) {
    if (repositoryId <= 0 || lastAssetId <= 0) {
      throw new IllegalArgumentException("Positive repository and asset IDs are required");
    }
    return encode("v1:" + String.format("%016x", repositoryId)
        + ":" + String.format("%016x", lastAssetId));
  }

  public DecodedContinuation decodeContinuation(String encoded) {
    try {
      Matcher matcher = CONTINUATION_PAYLOAD.matcher(decodeCanonical(encoded));
      if (!matcher.matches()) {
        throw new IllegalArgumentException("Invalid payload");
      }
      return new DecodedContinuation(
          positiveLong(matcher.group(1)), positiveLong(matcher.group(2)));
    } catch (IllegalArgumentException e) {
      throw new InvalidContinuationTokenException("Invalid continuation token", e);
    }
  }

  /**
   * Encodes a component ID. The marker keeps component IDs from decoding as asset IDs, because
   * both are numeric keys of different tables in the same repository.
   */
  public String encodeComponentId(String repositoryName, long componentId) {
    if (repositoryName == null || !REPOSITORY_NAME.matcher(repositoryName).matches()
        || componentId <= 0) {
      throw new IllegalArgumentException("Repository name and a positive component ID are required");
    }
    return encode(repositoryName + COMPONENT_ID_MARKER + String.format("%032x", componentId));
  }

  /**
   * Encodes a component search position: the repository being scanned and the last component ID
   * read in it, or {@code 0} when the scan resumes at the start of that repository.
   */
  public String encodeComponentContinuation(long repositoryId, long lastComponentId) {
    if (repositoryId <= 0 || lastComponentId < 0) {
      throw new IllegalArgumentException("A positive repository ID and a non-negative component ID are required");
    }
    return encode("c1:" + String.format("%016x", repositoryId)
        + ":" + String.format("%016x", lastComponentId));
  }

  public DecodedComponentContinuation decodeComponentContinuation(String encoded) {
    try {
      Matcher matcher = COMPONENT_CONTINUATION_PAYLOAD.matcher(decodeCanonical(encoded));
      if (!matcher.matches()) {
        throw new IllegalArgumentException("Invalid payload");
      }
      return new DecodedComponentContinuation(
          positiveLong(matcher.group(1)), nonNegativeLong(matcher.group(2)));
    } catch (IllegalArgumentException e) {
      throw new InvalidContinuationTokenException("Invalid continuation token", e);
    }
  }

  /**
   * Encodes a filtered asset search position: components of the repository before
   * {@code componentId} are done, and so are the assets of {@code componentId} up to
   * {@code lastAssetId} ({@code 0} when none of them is).
   */
  public String encodeAssetSearchContinuation(long repositoryId, long componentId, long lastAssetId) {
    if (repositoryId <= 0 || componentId <= 0 || lastAssetId < 0) {
      throw new IllegalArgumentException(
          "Positive repository and component IDs and a non-negative asset ID are required");
    }
    return encode("s1:" + String.format("%016x", repositoryId) + ":" + String.format("%016x", componentId)
        + ":" + String.format("%016x", lastAssetId));
  }

  public DecodedAssetSearchContinuation decodeAssetSearchContinuation(String encoded) {
    try {
      Matcher matcher = ASSET_SEARCH_CONTINUATION_PAYLOAD.matcher(decodeCanonical(encoded));
      if (!matcher.matches()) {
        throw new IllegalArgumentException("Invalid payload");
      }
      return new DecodedAssetSearchContinuation(
          positiveLong(matcher.group(1)), positiveLong(matcher.group(2)), nonNegativeLong(matcher.group(3)));
    } catch (IllegalArgumentException e) {
      throw new InvalidContinuationTokenException("Invalid continuation token", e);
    }
  }

  private static String encode(String payload) {
    return ENCODER.encodeToString(payload.getBytes(StandardCharsets.UTF_8));
  }

  private static String decodeCanonical(String encoded) {
    if (encoded == null || encoded.isBlank() || encoded.length() > 512) {
      throw new IllegalArgumentException("Invalid opaque identifier");
    }
    byte[] decoded = DECODER.decode(encoded);
    String payload = new String(decoded, StandardCharsets.UTF_8);
    if (!encode(payload).equals(encoded)) {
      throw new IllegalArgumentException("Non-canonical base64url");
    }
    return payload;
  }

  private static long positiveLong(String hex) {
    try {
      long value = new BigInteger(hex, 16).longValueExact();
      if (value <= 0) {
        throw new ArithmeticException("not positive");
      }
      return value;
    } catch (ArithmeticException e) {
      throw new IllegalArgumentException("Identifier is outside the supported range", e);
    }
  }

  private static long nonNegativeLong(String hex) {
    try {
      long value = new BigInteger(hex, 16).longValueExact();
      if (value < 0) {
        throw new ArithmeticException("negative");
      }
      return value;
    } catch (ArithmeticException e) {
      throw new IllegalArgumentException("Identifier is outside the supported range", e);
    }
  }

  public record DecodedAssetId(String repositoryName, long assetId) {}

  public record DecodedContinuation(long repositoryId, long lastAssetId) {}

  public record DecodedComponentContinuation(long repositoryId, long lastComponentId) {}

  public record DecodedAssetSearchContinuation(long repositoryId, long componentId, long lastAssetId) {}

  public static class InvalidAssetIdException extends RuntimeException {
    public InvalidAssetIdException(String message) {
      super(message);
    }

    public InvalidAssetIdException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  public static final class InvalidContinuationTokenException extends RuntimeException {
    public InvalidContinuationTokenException(String message) {
      super(message);
    }

    public InvalidContinuationTokenException(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
