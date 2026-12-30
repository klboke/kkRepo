package com.github.klboke.kkrepo.server.repositories;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.ProxySettings;
import com.github.klboke.kkrepo.server.runtime.RepositoryValidationException;
import com.github.klboke.kkrepo.server.runtime.security.OutboundRequestPolicy;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RepositoryProxyConfigurationTest {
  private static final String REMOTE = "https://repository.example.org/";

  @Test
  void usesTheLegacyRemoteWhenProxyAttributesAreMissing() {
    var record = mock(RepositoryRecord.class);
    when(record.proxyRemoteUrl()).thenReturn(REMOTE);
    var settings = RepositoryProxyConfiguration.readProxyAttributes(record);
    assertEquals(new ProxySettings(REMOTE, null, null, null), settings);
    assertSame(settings, RepositoryProxyConfiguration.mergeProxy(settings, REMOTE, null));
    assertEquals(settings, RepositoryProxyConfiguration.mergeProxy(null, REMOTE, null));
  }

  @Test
  void readsLegacyScalarValuesAndDefaultsWithoutOverwritingTheRemote() {
    var record = mock(RepositoryRecord.class);
    when(record.proxyRemoteUrl()).thenReturn(REMOTE);
    when(record.attributes()).thenReturn(Map.of("proxy", Map.of(
        "autoBlock", "true", "contentMaxAgeMinutes", "60", "metadataMaxAgeMinutes", "invalid",
        "allowedRedirectHosts", List.of("cdn.example.org"))));
    var settings = RepositoryProxyConfiguration.readProxyAttributesOrDefaults(record);
    assertEquals(REMOTE, settings.remoteUrl());
    assertTrue(settings.autoBlock());
    assertEquals(60, settings.contentMaxAgeMinutes());
    assertNull(settings.metadataMaxAgeMinutes());
    assertEquals(0, settings.minimumReleaseAgeMinutes());
    assertEquals(List.of("cdn.example.org"), settings.allowedRedirectHosts());
  }

  @Test
  void requiresExplicitSettingsForFormatsWithoutADefaultRemote() {
    var proxies = new RepositoryProxyConfiguration(mock(OutboundRequestPolicy.class));
    assertThrows(RepositoryValidationException.class,
        () -> proxies.requireProxy(null, RepositoryFormat.RAW, null));
    var blank = new ProxySettings(" ", null, null, null);
    assertThrows(RepositoryValidationException.class,
        () -> proxies.requireProxy(blank, RepositoryFormat.RAW, null));
  }

  @Test
  void onlyWinGetAcceptsTheCacheHeaderOverrideAndRequiresACleanSourceRoot() {
    var proxies = new RepositoryProxyConfiguration(mock(OutboundRequestPolicy.class));
    var record = mock(RepositoryRecord.class);
    when(record.proxyRemoteUrl()).thenReturn(REMOTE);
    when(record.format()).thenReturn(RepositoryFormat.WINGET);
    assertTrue(RepositoryProxyConfiguration.readProxyAttributesOrDefaults(record).respectUpstreamCacheControl());
    when(record.attributes()).thenReturn(Map.of("proxy", Map.of("respectUpstreamCacheControl", false)));
    var settings = RepositoryProxyConfiguration.readProxyAttributesOrDefaults(record);
    assertThrows(RepositoryValidationException.class,
        () -> proxies.requireProxy(settings, RepositoryFormat.RAW, null));
    var saved = proxies.requireProxy(settings, RepositoryFormat.WINGET, null);
    assertEquals(false, RepositoryProxyConfiguration.proxyAttributes(saved).get("respectUpstreamCacheControl"));
    for (String suffix : List.of("api?query=1", "api#part")) {
      var invalid = new ProxySettings(REMOTE + suffix, null, null, null);
      assertThrows(RepositoryValidationException.class,
          () -> proxies.requireProxy(invalid, RepositoryFormat.WINGET, null));
    }
  }
}
