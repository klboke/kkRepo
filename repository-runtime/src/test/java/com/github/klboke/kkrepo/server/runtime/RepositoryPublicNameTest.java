package com.github.klboke.kkrepo.server.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.runtime.proxy.RepositoryOutboundBlock;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class RepositoryPublicNameTest {
  @Test
  void onlyTheEntryRepositoryKeepsTheNameUsedByTheClient() {
    var request = new MockHttpServletRequest();
    assertEquals("new", RepositoryPublicName.of(null, "new"));
    assertEquals("new", RepositoryPublicName.of(request, "new"));
    request.setAttribute(RepositoryRequestAttributes.REPOSITORY_ALIAS, "old");
    assertEquals("new", RepositoryPublicName.of(request, "new"));
    request.setAttribute(RepositoryRequestAttributes.REPOSITORY_RECORD, repository("new"));
    assertEquals("old", RepositoryPublicName.of(request, "new"));
    assertEquals("member", RepositoryPublicName.of(request, "member"));

    assertEquals("new", RepositoryPublicName.current("new"));
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    try {
      assertEquals("old", RepositoryPublicName.current("new"));
    } finally {
      RequestContextHolder.resetRequestAttributes();
    }
  }

  @Test
  void aRenameDuringTheRequestKeepsTheNameFromItsUrl() {
    var request = new MockHttpServletRequest();
    var old = repository("old");
    var renamed = repository("new");
    RepositoryPublicName.refresh(request, old, old);
    assertNull(request.getAttribute(RepositoryRequestAttributes.REPOSITORY_ALIAS));
    RepositoryPublicName.refresh(request, old, renamed);
    assertSame(renamed, request.getAttribute(RepositoryRequestAttributes.REPOSITORY_RECORD));
    assertEquals("old", RepositoryPublicName.of(request, "new"));
    // The URL already used an older alias.
    request.setAttribute(RepositoryRequestAttributes.REPOSITORY_ALIAS, "older");
    RepositoryPublicName.refresh(request, old, renamed);
    assertEquals("older", RepositoryPublicName.of(request, "new"));
  }

  @Test
  void backgroundWorkCarryingAFormerNameStillReadsTheCurrentOutboundSwitch() throws Exception {
    var repositories = mock(RepositoryDao.class);
    var block = new RepositoryOutboundBlock(repositories);
    when(repositories.findByAlias("old")).thenReturn(Optional.of(repository("new")));
    block.check("old");
    assertThrows(RepositoryOutboundBlock.Blocked.class, () -> block.check("deleted"));
  }

  static RepositoryRecord repository(String name) {
    return new RepositoryRecord(1L, name, null, null, null, true, null, null, null, null, null, null, true, Map.of());
  }
}
