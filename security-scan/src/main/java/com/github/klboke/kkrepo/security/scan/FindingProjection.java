package com.github.klboke.kkrepo.security.scan;

import com.github.klboke.kkrepo.security.scan.ScannerContract.Finding;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/** A single report's distinct findings in encounter order, bounded before serialization or storage. */
public record FindingProjection(Map<String, Finding> byKey, boolean truncated) {
  public static FindingProjection collect(Iterable<Finding> findings) {
    return collect(findings, Function.identity());
  }

  public static <T> FindingProjection collect(Iterable<T> matches, Function<T, Finding> mapper) {
    Map<String, Finding> retained = new LinkedHashMap<>();
    for (T match : matches) {
      Finding finding = mapper.apply(match);
      String key = ScanFingerprints.finding(finding);
      if (retained.containsKey(key)) continue;
      if (retained.size() == ScannerContract.MAX_FINDING_PROJECTION_COUNT) {
        return new FindingProjection(Collections.unmodifiableMap(retained), true);
      }
      retained.put(key, finding);
    }
    return new FindingProjection(Collections.unmodifiableMap(retained), false);
  }
}
