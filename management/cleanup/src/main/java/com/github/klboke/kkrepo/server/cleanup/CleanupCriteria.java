package com.github.klboke.kkrepo.server.cleanup;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.server.cleanup.CleanupSubjectScanner.Subject;
import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

final class CleanupCriteria {
  private static final int MAX_PATTERN_LENGTH = 512;
  private static final int MAX_AGE_DAYS = 36_500;
  private static final int MAX_RETAIN_COUNT = 10_000;
  private static final int DEFAULT_METADATA_SCAN_LIMIT = 64;
  private static final int MAX_METADATA_SCAN_LIMIT = 512;
  private static final String METADATA_LIMIT = "metadataScanLimitPerRepository";

  static final String DOWNLOAD_FALLBACK = "useLastUpdatedForMissingDownloads";

  private final String patternText;
  private final String patternType;
  private final Pattern pattern;
  private final Integer publishedOlderThanDays;
  private final Integer lastDownloadedOlderThanDays;
  private final boolean useLastUpdatedForMissingDownloads;
  private final Integer retainCount;
  private final int metadataScanLimit;

  private final String releaseType;
  private final String tagGlob;
  private final String protectedTagGlob;
  private final Pattern tags;
  private final Pattern protectedTags;

  private CleanupCriteria(
      String patternText,
      String patternType,
      Pattern pattern,
      Integer publishedOlderThanDays,
      Integer lastDownloadedOlderThanDays,
      boolean useLastUpdatedForMissingDownloads,
      Integer retainCount, int metadataScanLimit, String releaseType, String tagGlob, String protectedTagGlob) {
    this.releaseType = releaseType;
    this.tagGlob = tagGlob;
    this.protectedTagGlob = protectedTagGlob;
    this.tags = compilePattern(tagGlob, "GLOB");
    this.protectedTags = compilePattern(protectedTagGlob, "GLOB");
    this.patternText = patternText;
    this.patternType = patternType;
    this.pattern = pattern;
    this.publishedOlderThanDays = publishedOlderThanDays;
    this.lastDownloadedOlderThanDays = lastDownloadedOlderThanDays;
    this.useLastUpdatedForMissingDownloads = useLastUpdatedForMissingDownloads;
    this.retainCount = retainCount;
    this.metadataScanLimit = metadataScanLimit;
  }

  // Older workers reject unfamiliar modes. Never let them execute a scoped policy as a
  // broader component or manifest deletion during a rolling upgrade.
  private static final String SCOPED_MODE = "SCOPED_COMPONENT";
  static final String SNAPSHOT_MODE = "MAVEN_SNAPSHOT_BUILDS";

  static boolean snapshotMode(Map<String, Object> raw) {
    return raw != null && SNAPSHOT_MODE.equals(raw.get("mode"));
  }

  @SuppressWarnings("unchecked")
  static Map<String, Object> rules(Map<String, Object> raw) {
    if (raw == null) return Map.of();
    if (!snapshotMode(raw)) {
      if (raw.containsKey("mode") && !"COMPONENT".equals(raw.get("mode")) && !SCOPED_MODE.equals(raw.get("mode"))) {
        throw new CleanupValidationException("unsupported cleanup criteria mode");
      }
      return raw;
    }
    if (raw.size() != 2 || !(raw.get("snapshot") instanceof Map<?, ?>)) {
      throw new CleanupValidationException("snapshot mode requires nested snapshot rules only");
    }
    return (Map<String, Object>) raw.get("snapshot");
  }

  static CleanupCriteria parse(Map<String, Object> raw) {
    Map<String, Object> value = rules(raw);
    boolean snapshot = snapshotMode(raw);
    for (String key : value.keySet()) {
      boolean supported = switch (key) {
        case "pattern", "patternType", "publishedOlderThanDays", "lastDownloadedOlderThanDays",
            "retainCount" -> true;
        case METADATA_LIMIT -> snapshot;
        case "mode", "releaseType", "tagPattern", "protectedTagPattern", "includeNeverDownloaded",
            DOWNLOAD_FALLBACK -> !snapshot;
        default -> false;
      };
      if (!supported) throw new CleanupValidationException("unsupported cleanup criterion: " + key);
    }
    String releaseType = text(value, "releaseType");
    if (value.containsKey("releaseType") && !("RELEASE".equals(releaseType) || "PRERELEASE".equals(releaseType))) {
      throw new CleanupValidationException("releaseType must be RELEASE or PRERELEASE");
    }
    String tagGlob = glob(value, "tagPattern");
    String protectedTagGlob = glob(value, "protectedTagPattern");
    String patternText = text(value, "pattern");
    if (patternText == null && (value.containsKey("pattern") || value.containsKey("patternType"))) {
      throw new CleanupValidationException("criteria.pattern must be nonempty when a pattern is configured");
    }
    String patternType = text(value, "patternType");
    patternType = patternType == null ? "GLOB" : patternType.trim().toUpperCase(Locale.ROOT);
    if (!patternType.equals("GLOB") && !patternType.equals("REGEX")) {
      throw new CleanupValidationException("criteria.patternType must be GLOB or REGEX");
    }
    if (patternText != null && patternText.length() > MAX_PATTERN_LENGTH) {
      throw new CleanupValidationException("criteria.pattern must be at most 512 characters");
    }
    Pattern pattern = compilePattern(patternText, patternType);
    Integer publishedDays = integer(value, "publishedOlderThanDays");
    Integer downloadedDays = integer(value, "lastDownloadedOlderThanDays");
    if (value.containsKey(DOWNLOAD_FALLBACK)
        && (!(value.get(DOWNLOAD_FALLBACK) instanceof Boolean) || downloadedDays == null)) {
      throw new CleanupValidationException(DOWNLOAD_FALLBACK
          + " must be a boolean with lastDownloadedOlderThanDays");
    }
    Integer retainCount = integer(value, "retainCount");
    int metadataScanLimit = value.containsKey(METADATA_LIMIT)
        ? executionLimit(value.get(METADATA_LIMIT), MAX_METADATA_SCAN_LIMIT, METADATA_LIMIT)
        : DEFAULT_METADATA_SCAN_LIMIT;
    requireRange(publishedDays, 0, MAX_AGE_DAYS, "criteria.publishedOlderThanDays");
    requireRange(downloadedDays, 0, MAX_AGE_DAYS, "criteria.lastDownloadedOlderThanDays");
    requireRange(retainCount, 0, MAX_RETAIN_COUNT, "criteria.retainCount");
    if (snapshotMode(raw) && (retainCount == null || retainCount < 1)) {
      throw new CleanupValidationException("snapshot cleanup must retain at least one build");
    }
    if (publishedDays == null && downloadedDays == null && retainCount == null) {
      throw new CleanupValidationException(
          "at least one deletion criterion is required; pattern only narrows the scope");
    }
    return new CleanupCriteria(
        patternText,
        patternType,
        pattern,
        publishedDays,
        downloadedDays,
        snapshot || Boolean.TRUE.equals(value.get(DOWNLOAD_FALLBACK)),
        retainCount, metadataScanLimit, releaseType, tagGlob, protectedTagGlob);
  }

  static CleanupCriteria forFormat(Map<String, Object> raw,
      RepositoryFormat format, CleanupPolicyCapabilities capabilities) {
    CleanupCriteria criteria = parse(raw);
    if (snapshotMode(raw) && format != RepositoryFormat.MAVEN2) {
      throw new CleanupValidationException("snapshot build cleanup requires a Maven hosted repository");
    }
    if (criteria.releaseType != null && !capabilities.supportsReleaseType(format)) {
      throw new CleanupValidationException("releaseType is not available for format " + format);
    }
    if ((criteria.tags != null || criteria.protectedTags != null) && format != RepositoryFormat.DOCKER) {
      throw new CleanupValidationException("tag rules require a Docker repository");
    }
    if (criteria.retainCount != null && !capabilities.supportsRetainCount(format)) {
      throw new CleanupValidationException("retainCount is not available for format " + format);
    }
    if (criteria.lastDownloadedOlderThanDays != null && !capabilities.supportsLastDownloaded(format)) {
      throw new CleanupValidationException("lastDownloadedOlderThanDays is not available for format " + format);
    }
    return criteria;
  }

  Map<String, Object> storedRules(Map<String, Object> raw) {
    if (snapshotMode(raw)) {
      // Keep the legacy representation for 64 so saving an unchanged policy cannot pause it.
      Map<String, Object> snapshot = new LinkedHashMap<>(rules(raw));
      if (metadataScanLimit == DEFAULT_METADATA_SCAN_LIMIT) snapshot.remove(METADATA_LIMIT);
      else snapshot.put(METADATA_LIMIT, metadataScanLimit);
      return Map.of("mode", SNAPSHOT_MODE, "snapshot", java.util.Collections.unmodifiableMap(snapshot));
    }
    if (releaseType == null && tags == null && protectedTags == null) return raw;
    Map<String, Object> guarded = new LinkedHashMap<>(raw);
    guarded.put("mode", SCOPED_MODE);
    return java.util.Collections.unmodifiableMap(guarded);
  }

  boolean matchesRelease(RepositoryFormat format, String version) {
    if (releaseType == null) return true;
    if (version == null) return false;
    try {
      return CleanupPolicyCapabilities.isPrerelease(format, version) == releaseType.equals("PRERELEASE");
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  boolean tagMode() {
    return tags != null;
  }

  boolean matchesTag(String tag) {
    return tags != null && tags.matches(tag);
  }

  boolean protectsTag(String tag) {
    return protectedTags != null && protectedTags.matches(tag);
  }

  private static String glob(Map<String, Object> value, String key) {
    String glob = text(value, key);
    if (value.containsKey(key) && (glob == null || glob.length() > MAX_PATTERN_LENGTH)) {
      throw new CleanupValidationException(key + " must be between 1 and 512 characters");
    }
    return glob;
  }

  boolean matchesPattern(String coordinate) {
    return pattern == null || pattern.matches(coordinate == null ? "" : coordinate);
  }

  boolean matchesPublishedAt(Instant publishedAt, Instant cutoff) {
    if (publishedOlderThanDays == null) {
      return true;
    }
    return publishedAt != null
        && publishedAt.isBefore(cutoff.minus(publishedOlderThanDays, ChronoUnit.DAYS));
  }

  private Instant downloadAgeAt(Subject subject) {
    return useLastUpdatedForMissingDownloads ? subject.downloadAgeAt() : subject.lastDownloadedAt();
  }

  boolean matchesDownloadAge(Subject subject, Instant cutoff) {
    return matchesDownloadAge(subject.lastDownloadedAt(), subject.downloadAgeAt(), cutoff);
  }

  boolean matchesDownloadAge(Instant downloaded, Instant withFallback, Instant cutoff) {
    if (lastDownloadedOlderThanDays == null) return true;
    Instant ageAt = useLastUpdatedForMissingDownloads ? withFallback : downloaded;
    return ageAt != null && ageAt.isBefore(cutoff.minus(lastDownloadedOlderThanDays, ChronoUnit.DAYS));
  }

  Integer publishedOlderThanDays() {
    return publishedOlderThanDays;
  }

  Integer lastDownloadedOlderThanDays() {
    return lastDownloadedOlderThanDays;
  }

  Integer retainCount() {
    return retainCount;
  }

  int metadataScanLimit() {
    return metadataScanLimit;
  }

  Map<String, Object> matchReason(Subject subject, Integer versionRank) {
    Map<String, Object> reason = new LinkedHashMap<>();
    if (releaseType != null) reason.put("releaseType", releaseType);
    if (tagGlob != null) reason.put("tagPattern", tagGlob);
    if (protectedTagGlob != null) reason.put("protectedTagPattern", protectedTagGlob);
    if (pattern != null) {
      reason.put("patternType", patternType);
      reason.put("pattern", patternText);
    }
    if (publishedOlderThanDays != null) {
      reason.put("publishedOlderThanDays", publishedOlderThanDays);
    }
    if (lastDownloadedOlderThanDays != null) {
      reason.put("lastDownloadedOlderThanDays", lastDownloadedOlderThanDays);
      Instant ageAt = downloadAgeAt(subject);
      reason.put("downloadAgeAt", ageAt.toString());
      reason.put("downloadAgeSource", ageAt.equals(subject.lastDownloadedAt())
          ? "LAST_DOWNLOADED" : "LAST_UPDATED");
    }
    if (retainCount != null) {
      reason.put("retainCount", retainCount);
      if (versionRank != null) reason.put("versionRank", versionRank);
    }
    return Map.copyOf(reason);
  }

  private static Pattern compilePattern(String raw, String type) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    String expression = type.equals("GLOB") ? globToRegex(raw.trim()) : raw.trim();
    try {
      return Pattern.compile(expression);
    } catch (PatternSyntaxException e) {
      throw new CleanupValidationException("criteria.pattern is invalid: " + e.getMessage());
    }
  }

  private static String globToRegex(String glob) {
    StringBuilder regex = new StringBuilder("^");
    for (int i = 0; i < glob.length(); i++) {
      char current = glob.charAt(i);
      if (current == '*') {
        regex.append(".*");
      } else if (current == '?') {
        regex.append('.');
      } else {
        if ("\\.[]{}()+-^$|".indexOf(current) >= 0) {
          regex.append('\\');
        }
        regex.append(current);
      }
    }
    return regex.append('$').toString();
  }

  static int executionLimit(Object value, int max, String field) {
    if (!(value instanceof Number)) throw new CleanupValidationException(field + " must be an integer");
    try {
      int limit = Integer.parseInt(value.toString());
      requireRange(limit, 1, max, field);
      return limit;
    } catch (NumberFormatException e) {
      throw new CleanupValidationException(field + " must be an integer");
    }
  }

  private static void requireRange(Integer value, int min, int max, String field) {
    if (value != null && (value < min || value > max)) {
      throw new CleanupValidationException(field + " must be between " + min + " and " + max);
    }
  }

  private static String text(Map<String, Object> value, String key) {
    Object raw = value.get(key);
    if (raw != null && !(raw instanceof String)) throw new CleanupValidationException(key + " must be text");
    return raw == null || raw.toString().isBlank() ? null : raw.toString().trim();
  }

  private static Integer integer(Map<String, Object> value, String key) {
    String raw = value.get(key) == null ? null : value.get(key).toString().trim();
    if (raw == null) {
      return null;
    }
    try {
      return Integer.valueOf(raw);
    } catch (NumberFormatException e) {
      throw new CleanupValidationException(key + " must be an integer");
    }
  }

}
