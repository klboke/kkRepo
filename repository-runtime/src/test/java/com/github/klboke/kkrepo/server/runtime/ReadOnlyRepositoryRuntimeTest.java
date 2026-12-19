package com.github.klboke.kkrepo.server.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.runtime.proxy.RepositoryOutboundBlock;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class ReadOnlyRepositoryRuntimeTest {
  @Test
  void replicaDisablesRefreshStreamingAndOutboundAttempts() {
    var dao = mock(RepositoryDao.class);
    String url = "https://registry.npmjs.org/";
    when(dao.findByName("npm-proxy")).thenReturn(Optional.of(new RepositoryRecord(
        10L, "npm-proxy", RepositoryFormat.NPM, RepositoryType.PROXY, "npm-proxy",
        true, 1L, null, url, null, null, "ALLOW", true, Map.of("proxy", Map.of(
            "remoteUrl", url, "contentMaxAge", 10, "metadataMaxAge", 20, "streamingEnabled", true)))));
    var registry = new RepositoryRuntimeRegistry(dao, 0);
    assertTrue(registry.resolve("npm-proxy").orElseThrow().streamingEnabled());

    var reader = new RepositoryRuntimeRegistry(dao, 0);
    ReflectionTestUtils.setField(reader, "readOnly", true);
    var proxy = reader.resolve("npm-proxy").orElseThrow();
    assertEquals(-1, proxy.contentMaxAgeMinutes());
    assertEquals(-1, proxy.metadataMaxAgeMinutes());
    assertFalse(proxy.streamingEnabled());

    var outbound = new RepositoryOutboundBlock(dao);
    ReflectionTestUtils.setField(outbound, "readOnly", true);
    assertThrows(RepositoryOutboundBlock.Blocked.class, () -> outbound.check(proxy.name()));
  }
}
