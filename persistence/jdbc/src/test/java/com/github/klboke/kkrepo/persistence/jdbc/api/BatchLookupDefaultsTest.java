package com.github.klboke.kkrepo.persistence.jdbc.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingRepositoryRecord;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The portable batch lookups must agree with the single-row methods they stand in for. */
class BatchLookupDefaultsTest {
  @Test
  void repositoriesAreLoadedOnceAndMissingIdsAreSkipped() {
    RepositoryDao dao = mock(RepositoryDao.class, CALLS_REAL_METHODS);
    RepositoryRecord first = mock(RepositoryRecord.class);
    doReturn(Optional.of(first)).when(dao).findById(1L);
    doReturn(Optional.empty()).when(dao).findById(2L);

    assertEquals(List.of(first), dao.findByIds(List.of(1L, 2L, 1L)));
    verify(dao).findById(1L);
    assertEquals(List.of(), dao.findByIds(null));
    assertEquals(List.of(), dao.findByIds(List.of()));
  }

  @Test
  void sessionMembershipsAndCountsCoverEachSessionOnce() {
    StagingDao dao = mock(StagingDao.class, CALLS_REAL_METHODS);
    StagingRepositoryRecord membership = mock(StagingRepositoryRecord.class);
    doReturn(List.of(membership)).when(dao).listRepositories(5L);
    doReturn(List.of()).when(dao).listRepositories(6L);
    doReturn(3L).when(dao).countItems(5L);
    doReturn(0L).when(dao).countItems(6L);

    assertEquals(List.of(membership), dao.listRepositoriesBySessionIds(List.of(5L, 6L, 5L)));
    assertEquals(Map.of(5L, 3L, 6L, 0L), dao.countItemsBySessionIds(List.of(5L, 6L, 5L)));

    StagingDao unused = mock(StagingDao.class, CALLS_REAL_METHODS);
    assertEquals(List.of(), unused.listRepositoriesBySessionIds(List.of()));
    assertEquals(Map.of(), unused.countItemsBySessionIds(null));
    verify(unused, never()).listRepositories(anyLong());
  }
}
