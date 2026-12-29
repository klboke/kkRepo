package com.github.klboke.kkrepo.staging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingGroupChangeRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingPromotionRecord;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Projection helpers of the staging API records, used by the orchestration module. */
class StagingServiceViewsTest {

  @Test
  void itemViewProjectsTheStagingItem() {
    Instant now = Instant.now();
    StagingItemRecord item = new StagingItemRecord(
        5L, 1L, 2L, RepositoryFormat.RAW, "docs/a.bin", new byte[32], "ADD", "STAGED", 3L, 11L,
        "text/plain", 4L, "sha256", "md5", "sha1", "source", null, null, Map.of("k", "v"),
        now, now);

    StagingService.StagingItemView view = StagingService.StagingItemView.of(item);

    assertEquals(5L, view.id());
    assertEquals("raw", view.format());
    assertEquals("docs/a.bin", view.logicalPath());
    assertEquals(Map.of("k", "v"), view.attributes());
  }

  @Test
  void reportViewReadsThePromotionBody() {
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        9L, 1L, "SUCCEEDED", "fence", "sha", Map.of(
            "promotable", true,
            "items", List.of(Map.of("path", "docs/a.bin")),
            "error", "boom"),
        Instant.now(), Instant.now(), Instant.now());

    StagingService.StagingReport report = StagingService.StagingReport.fromRecord(promotion);

    assertTrue(report.promotable());
    assertEquals("sha", report.manifestSha256());
    assertEquals(1, report.items().size());
    assertEquals("boom", report.error());
  }

  @Test
  void reportViewToleratesAMissingOrMalformedBody() {
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        9L, 1L, "FAILED", null, null, Map.of("items", "nope"), null, null, Instant.now());

    StagingService.StagingReport report = StagingService.StagingReport.fromRecord(promotion);

    assertFalse(report.promotable());
    assertNull(report.error());
    assertEquals(List.of(), report.items());
  }

  @Test
  void groupChangeViewCarriesBothRepositoryNames() {
    StagingGroupChangeRecord change = new StagingGroupChangeRecord(
        5L, 1L, 9L, 2L, "ADD", 0, "STAGED", Instant.now(), Instant.now());

    StagingService.GroupChangeView view =
        StagingService.GroupChangeView.from(change, "group", "member");

    assertEquals("group", view.groupRepository());
    assertEquals("member", view.memberRepository());
  }
}
