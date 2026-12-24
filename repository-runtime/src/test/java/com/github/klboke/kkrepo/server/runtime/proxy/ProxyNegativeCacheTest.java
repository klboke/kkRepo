package com.github.klboke.kkrepo.server.runtime.proxy;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.server.runtime.RepositoryContentToken;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.support.InMemorySharedCache;
import org.junit.jupiter.api.Test;

class ProxyNegativeCacheTest {
  @Test
  void emptyLookupsSkipTokenReadsAndOldMissesExpireOnGenerationChange() {
    var tokens = mock(RepositoryContentToken.class);
    var runtime = mock(RepositoryRuntime.class);
    when(runtime.id()).thenReturn(17L);
    when(runtime.isProxy()).thenReturn(true);
    when(runtime.negativeCacheMinutes()).thenReturn(1440);
    var cache = new ProxyNegativeCache(new InMemorySharedCache(), true, 5, null, tokens);

    assertFalse(cache.isNotFoundCached(runtime, "file.txt"));
    verifyNoInteractions(tokens);
    when(tokens.currentContentToken(17L)).thenReturn("1");
    cache.rememberNotFound(runtime, "file.txt", cache.captureToken(runtime));
    assertTrue(cache.isNotFoundCached(runtime, "file.txt"));
    String inFlight = cache.captureToken(runtime);
    when(tokens.currentContentToken(17L)).thenReturn("2");
    assertFalse(cache.isNotFoundCached(runtime, "file.txt"));
    cache.rememberNotFound(runtime, "late.txt", inFlight);
    assertFalse(cache.isNotFoundCached(runtime, "late.txt"));
    cache.rememberNotFound(runtime, "file.txt", cache.captureToken(runtime));
    assertTrue(cache.isNotFoundCached(runtime, "file.txt"));
    when(runtime.negativeCacheMinutes()).thenReturn(0);
    cache.rememberNotFound(runtime, "file.txt", cache.captureToken(runtime));
    assertFalse(cache.isNotFoundCached(runtime, "file.txt"));
  }
}
