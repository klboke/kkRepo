package com.github.klboke.kkrepo.server.runtime.proxy;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.cache.SharedCache;
import com.github.klboke.kkrepo.server.runtime.RepositoryContentToken;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.support.InMemorySharedCache;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ProxyNegativeCacheTest {
  @ParameterizedTest
  @CsvSource({
      ",30",
      "'  ',30",
      "invalid,30",
      "-1,30",
      "120,120",
      "7200,1800",
      "'Thu, 1 Jan 1970 00:01:30 GMT',90",
      "'Thu, 1 Jan 1970 01:00:00 GMT',1800",
      "0,0",
      "'Wed, 31 Dec 1969 23:59:59 GMT',0"
  })
  void refusalDelayIsBoundedAndSupportsBothRetryAfterFormats(String retryAfter, long seconds) {
    var store = mock(SharedCache.class);
    var cache = new ProxyNegativeCache(store, true, 1440);
    var runtime = mock(RepositoryRuntime.class);
    when(runtime.isProxy()).thenReturn(true);
    when(runtime.negativeCacheMinutes()).thenReturn(null);
    cache.rememberRefused(runtime, "pkg", cache.captureToken(runtime), false, retryAfter, Instant.EPOCH);
    if (seconds == 0) {
      verifyNoInteractions(store);
    } else {
      verify(store).putString(anyString(), anyString(), anyString(), eq(Duration.ofSeconds(seconds)));
    }
  }

  @Test
  void refusalRespectsMethodPathRepositoryGenerationAndInvalidation() {
    var tokens = mock(RepositoryContentToken.class);
    var runtime = mock(RepositoryRuntime.class);
    when(runtime.id()).thenReturn(17L);
    when(runtime.isProxy()).thenReturn(true);
    when(runtime.negativeCacheMinutes()).thenReturn(null);
    when(tokens.currentContentToken(17L)).thenReturn("1");
    var cache = new ProxyNegativeCache(new InMemorySharedCache(), true, 5, null, tokens);
    String token = cache.captureToken(runtime);
    cache.rememberRefused(runtime, "pkg", token, true, null, Instant.EPOCH);
    assertTrue(cache.isNotFoundCached(runtime, "pkg", true));
    assertFalse(cache.isNotFoundCached(runtime, "pkg"));
    cache.rememberRefused(runtime, "pkg", token, false, "120", Instant.EPOCH);
    assertTrue(cache.isNotFoundCached(runtime, "pkg"));
    assertFalse(cache.isNotFoundCached(runtime, "other"));
    cache.invalidate(runtime, "pkg");
    assertFalse(cache.isNotFoundCached(runtime, "pkg"));
    when(tokens.currentContentToken(17L)).thenReturn("2");
    cache.rememberRefused(runtime, "pkg", token, false, null, Instant.EPOCH);
    assertFalse(cache.isNotFoundCached(runtime, "pkg"));
    when(runtime.negativeCacheMinutes()).thenReturn(0);
    cache.rememberRefused(runtime, "pkg", cache.captureToken(runtime), false, "120", Instant.EPOCH);
    when(runtime.negativeCacheMinutes()).thenReturn(null);
    assertFalse(cache.isNotFoundCached(runtime, "pkg"));
  }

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

  @Test
  void confirmedMissUsesTheShorterOfOriginLifetimeAndRepositoryPolicy() {
    var store = mock(SharedCache.class);
    var cache = new ProxyNegativeCache(store, true, 5);
    var runtime = mock(RepositoryRuntime.class);
    when(runtime.isProxy()).thenReturn(true);
    when(runtime.negativeCacheMinutes()).thenReturn(null);
    String token = cache.captureToken(runtime);
    cache.rememberNotFound(runtime, "missing", token, Duration.ZERO);
    verifyNoInteractions(store);
    cache.rememberNotFound(runtime, "missing", token, Duration.ofSeconds(3));
    cache.rememberNotFound(runtime, "missing", token, Duration.ofHours(1));
    verify(store).putString(anyString(), anyString(), anyString(), eq(Duration.ofSeconds(3)));
    verify(store).putString(anyString(), anyString(), anyString(), eq(Duration.ofMinutes(5)));
  }
}
