package com.github.klboke.kkrepo.server.runtime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import java.util.EnumSet;
import org.junit.jupiter.api.Test;

class PublicationPollTest {
  @Test
  void eachReplicaRetriesTheDurableQueueAndResumesOnItsOwnCatalogRefresh() {
    var formats = EnumSet.of(RepositoryFormat.R);
    var first = new PublicationPoll(formats::contains, RepositoryFormat.APT);
    var second = new PublicationPoll(format -> false, RepositoryFormat.APT);
    long start = System.nanoTime();
    assertTrue(first.due(start));
    assertTrue(second.due(start));
    assertFalse(first.due(start + 500_000_000L));
    assertTrue(first.due(start + 5_000_000_000L));
    assertFalse(first.due(start + 5_500_000_000L));
    assertTrue(second.due(start + 5_500_000_000L));

    formats.add(RepositoryFormat.APT);
    assertTrue(first.due(start + 6_000_000_000L));
    assertFalse(second.due(start + 6_000_000_000L));
    assertTrue(second.due(start + 10_500_000_000L));
    assertTrue(first.due(start + 6_500_000_000L));
  }
}
