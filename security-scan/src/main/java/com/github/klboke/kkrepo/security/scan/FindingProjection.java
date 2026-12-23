package com.github.klboke.kkrepo.security.scan;

import com.github.klboke.kkrepo.security.scan.ScannerContract.Finding;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/** A single report's distinct findings in encounter order, bounded before serialization or storage. */
public record FindingProjection<K>(Map<K, Finding> byKey, boolean truncated) {
  public static FindingProjection<String> collect(Iterable<Finding> findings) {
    return collect(findings, Function.identity());
  }

  public static <T> FindingProjection<String> collect(Iterable<T> matches, Function<T, Finding> mapper) {
    return collect(matches, mapper, ScanFingerprints::finding);
  }

  /** The adapter only sends the retained values. Avoid hashing the server's storage key here. */
  public static <T> FindingProjection<?> forAdapter(Iterable<T> matches, Function<T, Finding> mapper) {
    return collect(matches, mapper, ScanFingerprints::identity);
  }

  private static <T, K> FindingProjection<K> collect(
      Iterable<T> matches, Function<T, Finding> mapper, Function<Finding, K> identity) {
    Map<K, Finding> retained = new LinkedHashMap<>();
    for (T match : matches) {
      Finding finding = mapper.apply(match);
      K key = identity.apply(finding);
      if (retained.size() == ScannerContract.MAX_FINDING_PROJECTION_COUNT) {
        if (retained.containsKey(key)) continue;
        return new FindingProjection<>(Collections.unmodifiableMap(retained), true);
      }
      retained.putIfAbsent(key, finding);
    }
    return new FindingProjection<>(Collections.unmodifiableMap(retained), false);
  }
}
