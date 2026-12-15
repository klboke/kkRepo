package com.github.klboke.kkrepo.server.securityscan;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanRun;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class SecurityScanAccessTest {
  private final SecurityScanDao scans = mock(SecurityScanDao.class);
  private final RepositoryDao repositories = mock(RepositoryDao.class);
  private final SecurityManagementService security = mock(SecurityManagementService.class);
  private final SecurityScanAccess access = new SecurityScanAccess(scans, repositories,
      security, new SecurityScanRepositoryScope(scans, repositories));
  private final AuthenticatedSubject actor = new AuthenticatedSubject("Local", "reader", "local",
      null, new PermissionSubject("Local", "reader", Set.of(), null));

  @Test
  void requiresAtLeastOneBrowsableRepositoryForAnExistingRun() {
    var run = mock(ScanRun.class);
    when(scans.findRun(12L)).thenReturn(Optional.of(run));
    when(scans.listRepositoryIdsForRun(12L)).thenReturn(List.of(1L, 2L));
    when(repositories.findById(1L)).thenReturn(Optional.empty());
    var repository = mock(RepositoryRecord.class);
    when(repository.name()).thenReturn("releases");
    when(repository.format()).thenReturn(RepositoryFormat.MAVEN2);
    when(repositories.findById(2L)).thenReturn(Optional.of(repository));
    var browse = new RepositoryPermission("releases", RepositoryFormat.MAVEN2, "*",
        PermissionAction.BROWSE);
    when(security.decide(actor.permissionSubject(), browse))
        .thenReturn(AccessDecision.deny("hidden"), AccessDecision.allow());

    var hidden = assertThrows(ResponseStatusException.class,
        () -> access.requireVisibleRun(actor, 12L));
    assertEquals(HttpStatus.NOT_FOUND, hidden.getStatusCode());
    assertDoesNotThrow(() -> access.requireVisibleRun(actor, 12L));
  }

  @Test
  void returnsNotFoundForMissingRuns() {
    when(scans.findRun(13L)).thenReturn(Optional.empty());
    var missing = assertThrows(ResponseStatusException.class,
        () -> access.requireVisibleRun(actor, 13L));
    assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode());
  }
}
