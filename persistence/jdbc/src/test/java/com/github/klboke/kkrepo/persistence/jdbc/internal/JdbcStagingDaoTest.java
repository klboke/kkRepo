package com.github.klboke.kkrepo.persistence.jdbc.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingGroupChangeRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingPromotionRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingRepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingSessionRecord;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JsonColumns;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.KeyHolder;

class JdbcStagingDaoTest {
  private static final Instant NOW = Instant.parse("2026-12-18T10:15:30Z");
  private static final byte[] LOGICAL_PATH_HASH = {4, 5, 6};

  private final List<String> queryStatements = new ArrayList<>();
  private final List<Object[]> queryArguments = new ArrayList<>();
  private final List<String> updateStatements = new ArrayList<>();
  private final List<Object[]> updateArguments = new ArrayList<>();
  private final List<String> queryForListStatements = new ArrayList<>();
  private final List<Object[]> queryForListArguments = new ArrayList<>();

  private JdbcTemplate jdbcTemplate;
  private JsonColumns jsonColumns;
  private JdbcStagingDao dao;

  @BeforeEach
  void setUp() {
    jdbcTemplate = mock(JdbcTemplate.class);
    jsonColumns = mock(JsonColumns.class);
    dao = new JdbcStagingDao(jdbcTemplate, jsonColumns);
  }

  @Test
  void insertSessionBindsColumnsAndReturnsGeneratedKey() throws SQLException {
    PreparedStatement statement = stubGeneratedKeyInsert(42L);

    long id = dao.insertSession(sessionRecord());

    assertEquals(42L, id);
    verify(statement).setString(1, "build-2026");
    verify(statement).setString(2, "OPEN");
    verify(statement).setLong(3, 4L);
    verify(statement).setString(4, "USER");
    verify(statement).setString(5, "alice");
    verify(statement).setTimestamp(6, Timestamp.from(NOW.plusSeconds(1)));
    verify(statement).setTimestamp(7, Timestamp.from(NOW.plusSeconds(3600)));
    verify(jsonColumns).bind(statement, 8, Map.of("job", "42"));
  }

  @Test
  void insertSessionDefaultsOpenedAtToNow() throws SQLException {
    PreparedStatement statement = stubGeneratedKeyInsert(42L);
    StagingSessionRecord record = new StagingSessionRecord(
        null, "build-2026", "OPEN", 0, "USER", "alice", null, null, null, null, null, null,
        Map.of());

    dao.insertSession(record);

    ArgumentCaptor<Timestamp> openedAt = ArgumentCaptor.forClass(Timestamp.class);
    verify(statement).setTimestamp(eq(6), openedAt.capture());
    assertNotNull(openedAt.getValue());
    verify(statement).setTimestamp(7, null);
  }

  @Test
  void findSessionByIdMapsSessionRow() throws SQLException {
    stubQueryRows(sessionRow());

    StagingSessionRecord record = dao.findSessionById(11L).orElseThrow();

    assertEquals(11L, record.id().longValue());
    assertEquals("build-2026", record.name());
    assertEquals("OPEN", record.state());
    assertEquals(4L, record.revision());
    assertEquals("USER", record.ownerSource());
    assertEquals("alice", record.ownerUserId());
    assertEquals(NOW, record.createdAt());
    assertEquals(NOW.plusSeconds(1), record.openedAt());
    assertNull(record.frozenAt());
    assertNull(record.finishedAt());
    assertEquals(NOW.plusSeconds(3600), record.expiresAt());
    assertEquals(9L, record.promotionId());
    assertEquals(Map.of("job", "42"), record.attributes());
    assertArrayEquals(new Object[]{11L}, lastQueryArguments());
  }

  @Test
  void findSessionByNameQueriesByName() throws SQLException {
    stubQueryRows(sessionRow());

    Optional<StagingSessionRecord> found = dao.findSessionByName("build-2026");

    assertTrue(found.isPresent());
    assertArrayEquals(new Object[]{"build-2026"}, lastQueryArguments());
  }

  @Test
  void lockSessionQueriesRowForUpdate() throws SQLException {
    stubQueryRows(sessionRow());

    assertTrue(dao.lockSession(11L).isPresent());

    assertTrue(lastQueryStatement().contains("FOR UPDATE"));
    assertArrayEquals(new Object[]{11L}, lastQueryArguments());
  }

  @Test
  void lockSessionByNameQueriesByNameForUpdate() throws SQLException {
    stubQueryRows(sessionRow());

    assertTrue(dao.lockSessionByName("build-2026").isPresent());

    assertTrue(lastQueryStatement().contains("FOR UPDATE"));
    assertArrayEquals(new Object[]{"build-2026"}, lastQueryArguments());
  }

  @Test
  void listSessionsWithoutStateUsesBoundedLimit() throws SQLException {
    stubQueryRows(sessionRow());

    List<StagingSessionRecord> sessions = dao.listSessions("  ", 10_000);

    assertEquals(1, sessions.size());
    assertArrayEquals(new Object[]{500}, lastQueryArguments());
    assertFalse(lastQueryStatement().contains("WHERE state"));
  }

  @Test
  void listSessionsWithStateFiltersByStateAndBoundsLimit() throws SQLException {
    stubQueryRows(sessionRow());

    dao.listSessions("OPEN", 0);

    assertArrayEquals(new Object[]{"OPEN", 1}, lastQueryArguments());
    assertTrue(lastQueryStatement().contains("WHERE state = ?"));
  }

  @Test
  void listExpiredActivePassesActiveStatesAndExpiry() throws SQLException {
    stubQueryRows(sessionRow());

    dao.listExpiredActive(NOW, 1_000);

    assertArrayEquals(
        new Object[]{"OPEN", "FROZEN", "PREFLIGHTED", "FAILED", Timestamp.from(NOW), 500},
        lastQueryArguments());
  }

  @Test
  void transitionSessionReturnsTrueWhenOneRowUpdated() {
    stubUpdates(1);

    boolean transitioned = dao.transitionSession(
        11L, 4L, List.of("OPEN", "FROZEN"), "PROMOTING", NOW, NOW.plusSeconds(60), 9L);

    assertTrue(transitioned);
    assertArrayEquals(
        new Object[]{"PROMOTING", Timestamp.from(NOW), Timestamp.from(NOW.plusSeconds(60)), 9L,
            11L, 4L, "OPEN", "FROZEN"},
        updateArguments.get(0));
    assertTrue(updateStatements.get(0).contains("revision = revision + 1"));
  }

  @Test
  void transitionSessionReturnsFalseWhenNoRowMatches() {
    stubUpdates(0);

    assertFalse(dao.transitionSession(11L, 4L, List.of("OPEN"), "FROZEN", null, null, null));

    assertEquals(1, updateArguments.size());
  }

  @Test
  void transitionSessionSkipsUpdateWithoutAllowedStates() {
    assertFalse(dao.transitionSession(11L, 4L, null, "FROZEN", null, null, null));
    assertFalse(dao.transitionSession(11L, 4L, List.of(), "FROZEN", null, null, null));
    assertFalse(dao.transitionSession(
        11L, 4L, Arrays.asList(null, " ", ""), "FROZEN", null, null, null));

    verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
  }

  @Test
  void transitionSessionDeduplicatesAllowedStates() {
    stubUpdates(1);

    dao.transitionSession(
        11L, 4L, Arrays.asList("OPEN", null, " ", "OPEN", "FROZEN"), "PROMOTING", null, null, null);

    Object[] args = updateArguments.get(0);
    assertEquals(8, args.length);
    assertEquals(11L, args[4]);
    assertEquals(4L, args[5]);
    assertEquals("OPEN", args[6]);
    assertEquals("FROZEN", args[7]);
  }

  @Test
  void updateSessionMetadataSerializesAttributes() {
    stubUpdates(1);
    Map<String, Object> attributes = Map.of("note", "retry");

    boolean updated = dao.updateSessionMetadata(11L, 4L, NOW, attributes);

    assertTrue(updated);
    assertArrayEquals(new Object[]{Timestamp.from(NOW), null, 11L, 4L}, updateArguments.get(0));
    verify(jsonColumns).parameter(attributes);
  }

  @Test
  void addRepositoryBindsMembership() throws SQLException {
    PreparedStatement statement = stubTryUpdate(1);

    dao.addRepository(11L, 3L, "maven2");

    verify(statement).setLong(1, 11L);
    verify(statement).setLong(2, 3L);
    verify(statement).setString(3, "maven2");
  }

  @Test
  void removeRepositoryReportsWhetherRowWasDeleted() {
    when(jdbcTemplate.update(anyString(), any(Object[].class))).thenReturn(1, 0);

    assertTrue(dao.removeRepository(11L, 3L));
    assertFalse(dao.removeRepository(11L, 3L));
  }

  @Test
  void hasRepositoryTreatsAnyPositiveCountAsPresent() {
    when(jdbcTemplate.queryForObject(anyString(), eq(Long.class), any(Object[].class)))
        .thenReturn(2L, 0L, (Long) null);

    assertTrue(dao.hasRepository(11L, 3L));
    assertFalse(dao.hasRepository(11L, 3L));
    assertFalse(dao.hasRepository(11L, 3L));
  }

  @Test
  void listRepositoriesMapsRows() throws SQLException {
    stubQueryRows(repositoryRow());

    List<StagingRepositoryRecord> repositories = dao.listRepositories(11L);

    assertEquals(1, repositories.size());
    StagingRepositoryRecord record = repositories.get(0);
    assertEquals(11L, record.sessionId());
    assertEquals(3L, record.repositoryId());
    assertEquals(RepositoryFormat.MAVEN2, record.format());
    assertEquals(NOW, record.createdAt());
    assertArrayEquals(new Object[]{11L}, lastQueryArguments());
  }

  @Test
  void listRepositoriesBySessionIdsReturnsEmptyWithoutIds() {
    assertEquals(List.of(), dao.listRepositoriesBySessionIds(null));
    assertEquals(List.of(), dao.listRepositoriesBySessionIds(List.of()));
    assertEquals(List.of(), dao.listRepositoriesBySessionIds(Arrays.asList(null, null)));

    verifyNoInteractions(jdbcTemplate);
  }

  @Test
  void listRepositoriesBySessionIdsQueriesDistinctIds() throws SQLException {
    stubQueryRows(repositoryRow());

    List<StagingRepositoryRecord> repositories =
        dao.listRepositoriesBySessionIds(Arrays.asList(5L, null, 5L, 6L));

    assertEquals(1, repositories.size());
    assertArrayEquals(new Object[]{5L, 6L}, lastQueryArguments());
    assertTrue(lastQueryStatement().contains("session_id IN (?,?)"));
  }

  @Test
  void lockRepositoriesReturnsEmptyWithoutIds() {
    assertEquals(List.of(), dao.lockRepositories(null));
    assertEquals(List.of(), dao.lockRepositories(List.of()));

    verifyNoInteractions(jdbcTemplate);
  }

  @Test
  void lockRepositoriesLocksDistinctSortedIds() {
    when(jdbcTemplate.queryForList(anyString(), eq(Long.class), any(Object[].class)))
        .thenAnswer(invocation -> {
          queryForListStatements.add(invocation.getArgument(0));
          queryForListArguments.add(varArgs(invocation, 2));
          return List.of(3L, 9L);
        });

    List<Long> locked = dao.lockRepositories(Arrays.asList(9L, null, 3L, 9L));

    assertEquals(List.of(3L, 9L), locked);
    assertArrayEquals(new Object[]{3L, 9L}, queryForListArguments.get(0));
    assertTrue(queryForListStatements.get(0).contains("FOR UPDATE"));
  }

  @Test
  void tryInsertItemBindsColumnsAndReturnsGeneratedKey() throws SQLException {
    PreparedStatement statement = stubTryInsert(21L);

    OptionalLong id = dao.tryInsertItem(itemRecord(null));

    assertEquals(OptionalLong.of(21L), id);
    verify(statement).setLong(1, 11L);
    verify(statement).setLong(2, 3L);
    verify(statement).setString(3, "npm");
    verify(statement).setString(4, "com/acme/app/1.0/app-1.0.tgz");
    verify(statement).setBytes(eq(5), aryEq(LOGICAL_PATH_HASH));
    verify(statement).setString(6, "ADD");
    verify(statement).setString(7, "STAGED");
    verify(statement).setObject(8, 5L);
    verify(statement).setObject(9, 6L);
    verify(statement).setString(10, "application/octet-stream");
    verify(statement).setObject(11, 1024L);
    verify(statement).setString(12, "sha256-value");
    verify(statement).setString(13, "md5-value");
    verify(statement).setString(14, "sha1-value");
    verify(statement).setString(15, "/tmp/source.tgz");
    verify(statement).setString(16, "expected-sha256");
    verify(statement).setObject(17, 2048L);
    verify(jsonColumns).bind(statement, 18, Map.of("origin", "cli"));
  }

  @Test
  void findItemMapsRow() throws SQLException {
    stubQueryRows(itemRow());

    StagingItemRecord record = dao.findItem(11L, 3L, LOGICAL_PATH_HASH).orElseThrow();

    assertEquals(21L, record.id().longValue());
    assertEquals(11L, record.sessionId());
    assertEquals(3L, record.repositoryId());
    assertEquals(RepositoryFormat.NPM, record.format());
    assertEquals("com/acme/app/1.0/app-1.0.tgz", record.logicalPath());
    assertEquals("ADD", record.action());
    assertEquals("STAGED", record.status());
    assertEquals(5L, record.blobStoreId());
    assertEquals(6L, record.assetBlobId());
    assertEquals(1024L, record.size());
    assertEquals(2048L, record.expectedSize());
    assertEquals(Map.of("origin", "cli"), record.attributes());
    assertEquals(NOW, record.createdAt());
    assertEquals(NOW.plusSeconds(5), record.updatedAt());
    Object[] args = lastQueryArguments();
    assertEquals(11L, args[0]);
    assertEquals(3L, args[1]);
    assertArrayEquals(LOGICAL_PATH_HASH, (byte[]) args[2]);
  }

  @Test
  void lockItemQueriesRowForUpdate() throws SQLException {
    stubQueryRows(itemRow());

    assertTrue(dao.lockItem(21L).isPresent());

    assertTrue(lastQueryStatement().contains("FOR UPDATE"));
    assertArrayEquals(new Object[]{21L}, lastQueryArguments());
  }

  @Test
  void listItemsBySessionMapsRows() throws SQLException {
    stubQueryRows(itemRow());

    assertEquals(1, dao.listItems(11L).size());
    assertArrayEquals(new Object[]{11L}, lastQueryArguments());
  }

  @Test
  void listItemsByStatusPassesStatus() throws SQLException {
    stubQueryRows(itemRow());

    assertEquals(1, dao.listItems(11L, "STAGED").size());
    assertArrayEquals(new Object[]{11L, "STAGED"}, lastQueryArguments());
  }

  @Test
  void countItemsReturnsZeroForMissingCount() {
    when(jdbcTemplate.queryForObject(anyString(), eq(Long.class), any(Object[].class)))
        .thenReturn(3L, (Long) null);

    assertEquals(3L, dao.countItems(11L));
    assertEquals(0L, dao.countItems(11L));
  }

  @Test
  void countItemsBySessionIdsReturnsEmptyWithoutIds() {
    assertEquals(Map.of(), dao.countItemsBySessionIds(null));
    assertEquals(Map.of(), dao.countItemsBySessionIds(List.of()));
    assertEquals(Map.of(), dao.countItemsBySessionIds(Arrays.asList(null, null)));

    verifyNoInteractions(jdbcTemplate);
  }

  @Test
  void countItemsBySessionIdsCountsRowsAndDefaultsMissingSessions() {
    doAnswer(invocation -> {
      RowCallbackHandler handler = invocation.getArgument(1);
      handler.processRow(countRow(3L, 2L));
      handler.processRow(countRow(7L, 5L));
      return null;
    }).when(jdbcTemplate).query(anyString(), any(RowCallbackHandler.class), any(Object[].class));

    Map<Long, Long> counts = dao.countItemsBySessionIds(Arrays.asList(3L, 7L, 9L));

    assertEquals(Map.of(3L, 2L, 7L, 5L, 9L, 0L), counts);
  }

  @Test
  void updateItemRejectsMissingId() {
    IllegalArgumentException failure = assertThrows(
        IllegalArgumentException.class, () -> dao.updateItem(itemRecord(null)));

    assertEquals("Staging item id is required for update", failure.getMessage());
  }

  @Test
  void updateItemSerializesAttributesAndReturnsAffectedRows() {
    stubUpdates(1);
    StagingItemRecord record = itemRecord(21L);

    assertEquals(1, dao.updateItem(record));

    Object[] args = updateArguments.get(0);
    assertEquals(14, args.length);
    assertEquals("ADD", args[0]);
    assertEquals("STAGED", args[1]);
    assertEquals(5L, args[2]);
    assertEquals(6L, args[3]);
    assertEquals("application/octet-stream", args[4]);
    assertEquals(1024L, args[5]);
    assertEquals("sha256-value", args[6]);
    assertEquals("md5-value", args[7]);
    assertEquals("sha1-value", args[8]);
    assertEquals("/tmp/source.tgz", args[9]);
    assertEquals("expected-sha256", args[10]);
    assertEquals(2048L, args[11]);
    assertEquals(21L, args[13]);
    verify(jsonColumns).parameter(record.attributes());
  }

  @Test
  void updateItemStatusUpdatesRow() {
    stubUpdates(1);

    assertEquals(1, dao.updateItemStatus(21L, "PROMOTED"));

    assertArrayEquals(new Object[]{"PROMOTED", 21L}, updateArguments.get(0));
  }

  @Test
  void deleteItemDeletesById() {
    stubUpdates(1);

    assertEquals(1, dao.deleteItem(21L));

    assertArrayEquals(new Object[]{21L}, updateArguments.get(0));
    assertTrue(updateStatements.get(0).contains("DELETE FROM staging_item"));
  }

  @Test
  void deleteItemsDeletesBySession() {
    stubUpdates(2);

    assertEquals(2, dao.deleteItems(11L));

    assertArrayEquals(new Object[]{11L}, updateArguments.get(0));
  }

  @Test
  void findGroupChangeMapsRowWithoutPosition() throws SQLException {
    stubQueryRows(groupChangeRow(null));

    StagingGroupChangeRecord record = dao.findGroupChange(11L, 3L, 7L).orElseThrow();

    assertEquals(31L, record.id().longValue());
    assertEquals(11L, record.sessionId());
    assertEquals(3L, record.groupRepositoryId());
    assertEquals(7L, record.memberRepositoryId());
    assertEquals("ADD", record.action());
    assertNull(record.position());
    assertEquals("PENDING", record.status());
    assertEquals(NOW, record.createdAt());
    assertEquals(NOW.plusSeconds(5), record.updatedAt());
    assertArrayEquals(new Object[]{11L, 3L, 7L}, lastQueryArguments());
  }

  @Test
  void listGroupChangesMapsRowsWithPosition() throws SQLException {
    stubQueryRows(groupChangeRow(2));

    List<StagingGroupChangeRecord> changes = dao.listGroupChanges(11L);

    assertEquals(1, changes.size());
    assertEquals(2, changes.get(0).position());
    assertArrayEquals(new Object[]{11L}, lastQueryArguments());
  }

  @Test
  void upsertGroupChangeUpdatesExistingRow() {
    stubUpdates(1);

    dao.upsertGroupChange(groupChange(2));

    assertEquals(1, updateStatements.size());
    assertTrue(updateStatements.get(0).contains("UPDATE staging_group_change"));
    assertArrayEquals(
        new Object[]{"ADD", 2, "PENDING", 11L, 3L, 7L},
        updateArguments.get(0));
  }

  @Test
  void upsertGroupChangeInsertsWhenNoRowWasUpdated() {
    stubUpdates(0, 1);

    dao.upsertGroupChange(groupChange(null));

    assertEquals(2, updateStatements.size());
    assertTrue(updateStatements.get(1).contains("INSERT INTO staging_group_change"));
    assertArrayEquals(
        new Object[]{11L, 3L, 7L, "ADD", null, "PENDING"},
        updateArguments.get(1));
  }

  @Test
  void updateGroupChangeStatusUpdatesRow() {
    stubUpdates(1);

    assertEquals(1, dao.updateGroupChangeStatus(31L, "APPLIED"));

    assertArrayEquals(new Object[]{"APPLIED", 31L}, updateArguments.get(0));
  }

  @Test
  void deleteGroupChangeDeletesBySessionAndId() {
    stubUpdates(1);

    assertEquals(1, dao.deleteGroupChange(11L, 31L));

    assertArrayEquals(new Object[]{11L, 31L}, updateArguments.get(0));
  }

  @Test
  void deleteGroupChangesDeletesBySession() {
    stubUpdates(3);

    assertEquals(3, dao.deleteGroupChanges(11L));

    assertArrayEquals(new Object[]{11L}, updateArguments.get(0));
  }

  @Test
  void countSessionsByStateGroupsRowsIntoMap() throws SQLException {
    stubCountRows("OPEN", 3L);

    assertEquals(Map.of("OPEN", 3L), dao.countSessionsByState());
  }

  @Test
  void countItemsByStatusGroupsRowsIntoMap() throws SQLException {
    stubCountRows("STAGED", 5L);

    assertEquals(Map.of("STAGED", 5L), dao.countItemsByStatus());
  }

  @Test
  void countGroupChangesByStatusGroupsRowsIntoMap() throws SQLException {
    stubCountRows("PENDING", 2L);

    assertEquals(Map.of("PENDING", 2L), dao.countGroupChangesByStatus());
  }

  @Test
  void deleteSessionDeletesById() {
    stubUpdates(1);

    assertEquals(1, dao.deleteSession(11L));

    assertArrayEquals(new Object[]{11L}, updateArguments.get(0));
    assertTrue(updateStatements.get(0).contains("DELETE FROM staging_session"));
  }

  @Test
  void insertPromotionBindsColumnsAndReturnsGeneratedKey() throws SQLException {
    PreparedStatement statement = stubGeneratedKeyInsert(51L);

    assertEquals(51L, dao.insertPromotion(promotionRecord(null)));

    verify(statement).setLong(1, 11L);
    verify(statement).setString(2, "RUNNING");
    verify(statement).setString(3, "fence-1");
    verify(statement).setString(4, "manifest-sha");
    verify(jsonColumns).bind(statement, 5, Map.of("ok", true));
    verify(statement).setTimestamp(6, Timestamp.from(NOW));
    verify(statement).setTimestamp(7, null);
  }

  @Test
  void findPromotionMapsRow() throws SQLException {
    stubQueryRows(promotionRow());

    StagingPromotionRecord record = dao.findPromotion(51L).orElseThrow();

    assertEquals(51L, record.id().longValue());
    assertEquals(11L, record.sessionId());
    assertEquals("RUNNING", record.state());
    assertEquals("fence-1", record.fenceToken());
    assertEquals("manifest-sha", record.manifestSha256());
    assertEquals(Map.of("ok", true), record.report());
    assertEquals(NOW, record.startedAt());
    assertNull(record.finishedAt());
    assertEquals(NOW, record.createdAt());
    assertArrayEquals(new Object[]{51L}, lastQueryArguments());
  }

  @Test
  void lockPromotionQueriesRowForUpdate() throws SQLException {
    stubQueryRows(promotionRow());

    assertTrue(dao.lockPromotion(51L).isPresent());

    assertTrue(lastQueryStatement().contains("FOR UPDATE"));
    assertArrayEquals(new Object[]{51L}, lastQueryArguments());
  }

  @Test
  void findLatestPromotionOrdersByIdDescending() throws SQLException {
    stubQueryRows(promotionRow());

    assertTrue(dao.findLatestPromotion(11L).isPresent());

    assertTrue(lastQueryStatement().contains("ORDER BY id DESC"));
    assertArrayEquals(new Object[]{11L}, lastQueryArguments());
  }

  @Test
  void updatePromotionSerializesReport() {
    stubUpdates(1);
    Map<String, Object> report = Map.of("ok", true);

    assertEquals(1, dao.updatePromotion(51L, "SUCCEEDED", "manifest", report, NOW, null));

    assertArrayEquals(
        new Object[]{"SUCCEEDED", "manifest", null, Timestamp.from(NOW), null, 51L},
        updateArguments.get(0));
    verify(jsonColumns).parameter(report);
  }

  private String lastQueryStatement() {
    return queryStatements.get(queryStatements.size() - 1);
  }

  private Object[] lastQueryArguments() {
    return queryArguments.get(queryArguments.size() - 1);
  }

  private static Object[] varArgs(InvocationOnMock invocation, int index) {
    Object[] arguments = invocation.getArguments();
    if (arguments.length == index + 1 && arguments[index] instanceof Object[] array) {
      return array;
    }
    return Arrays.copyOfRange(arguments, index, arguments.length);
  }

  @SuppressWarnings("unchecked")
  private void stubQueryRows(ResultSet rs) {
    when(jdbcTemplate.query(anyString(), any(RowMapper.class), any(Object[].class)))
        .thenAnswer(invocation -> {
          queryStatements.add(invocation.getArgument(0));
          queryArguments.add(varArgs(invocation, 2));
          RowMapper<Object> mapper = invocation.getArgument(1);
          return List.of(mapper.mapRow(rs, 0));
        });
  }

  @SuppressWarnings("unchecked")
  private void stubCountRows(String key, long count) throws SQLException {
    ResultSet rs = mock(ResultSet.class);
    when(rs.getString(1)).thenReturn(key);
    when(rs.getLong(2)).thenReturn(count);
    when(jdbcTemplate.query(anyString(), any(RowMapper.class))).thenAnswer(invocation -> {
      RowMapper<Object> mapper = invocation.getArgument(1);
      return List.of(mapper.mapRow(rs, 0));
    });
  }

  private void stubUpdates(int... results) {
    when(jdbcTemplate.update(anyString(), any(Object[].class))).thenAnswer(invocation -> {
      updateStatements.add(invocation.getArgument(0));
      updateArguments.add(varArgs(invocation, 1));
      int index = updateStatements.size() - 1;
      return index < results.length ? results[index] : results[results.length - 1];
    });
  }

  private PreparedStatement stubGeneratedKeyInsert(long generatedKey) throws SQLException {
    PreparedStatement statement = mock(PreparedStatement.class);
    Connection connection = mock(Connection.class);
    when(connection.prepareStatement(anyString(), any(String[].class))).thenReturn(statement);
    when(jdbcTemplate.update(any(PreparedStatementCreator.class), any(KeyHolder.class)))
        .thenAnswer(invocation -> {
          PreparedStatementCreator creator = invocation.getArgument(0);
          KeyHolder keyHolder = invocation.getArgument(1);
          keyHolder.getKeyList().add(Map.of("id", generatedKey));
          creator.createPreparedStatement(connection);
          return 1;
        });
    return statement;
  }

  private PreparedStatement stubTryInsert(long generatedKey) throws SQLException {
    PreparedStatement statement = mock(PreparedStatement.class);
    Connection connection = mock(Connection.class);
    ResultSet generatedKeys = mock(ResultSet.class);
    when(connection.getAutoCommit()).thenReturn(true);
    when(connection.prepareStatement(anyString(), any(String[].class))).thenReturn(statement);
    when(statement.getGeneratedKeys()).thenReturn(generatedKeys);
    when(generatedKeys.next()).thenReturn(true);
    when(generatedKeys.getObject(1)).thenReturn(generatedKey);
    when(jdbcTemplate.execute(any(ConnectionCallback.class))).thenAnswer(invocation -> {
      ConnectionCallback<?> callback = invocation.getArgument(0);
      return callback.doInConnection(connection);
    });
    return statement;
  }

  private PreparedStatement stubTryUpdate(int executeUpdateResult) throws SQLException {
    PreparedStatement statement = mock(PreparedStatement.class);
    Connection connection = mock(Connection.class);
    when(connection.getAutoCommit()).thenReturn(true);
    when(connection.prepareStatement(anyString())).thenReturn(statement);
    when(statement.executeUpdate()).thenReturn(executeUpdateResult);
    when(jdbcTemplate.execute(any(ConnectionCallback.class))).thenAnswer(invocation -> {
      ConnectionCallback<?> callback = invocation.getArgument(0);
      return callback.doInConnection(connection);
    });
    return statement;
  }

  private static StagingSessionRecord sessionRecord() {
    return new StagingSessionRecord(
        11L, "build-2026", "OPEN", 4L, "USER", "alice", NOW, NOW.plusSeconds(1), null, null,
        NOW.plusSeconds(3600), 9L, Map.of("job", "42"));
  }

  private static StagingItemRecord itemRecord(Long id) {
    return new StagingItemRecord(
        id, 11L, 3L, RepositoryFormat.NPM, "com/acme/app/1.0/app-1.0.tgz", LOGICAL_PATH_HASH,
        "ADD", "STAGED", 5L, 6L, "application/octet-stream", 1024L, "sha256-value", "md5-value",
        "sha1-value", "/tmp/source.tgz", "expected-sha256", 2048L, Map.of("origin", "cli"),
        NOW, NOW.plusSeconds(5));
  }

  private static StagingGroupChangeRecord groupChange(Integer position) {
    return new StagingGroupChangeRecord(
        31L, 11L, 3L, 7L, "ADD", position, "PENDING", NOW, NOW.plusSeconds(5));
  }

  private static StagingPromotionRecord promotionRecord(Long id) {
    return new StagingPromotionRecord(
        id, 11L, "RUNNING", "fence-1", "manifest-sha", Map.of("ok", true), NOW, null, NOW);
  }

  private ResultSet sessionRow() throws SQLException {
    ResultSet rs = mock(ResultSet.class);
    when(rs.getLong("id")).thenReturn(11L);
    when(rs.getString("name")).thenReturn("build-2026");
    when(rs.getString("state")).thenReturn("OPEN");
    when(rs.getLong("revision")).thenReturn(4L);
    when(rs.getString("owner_source")).thenReturn("USER");
    when(rs.getString("owner_user_id")).thenReturn("alice");
    when(rs.getTimestamp("created_at")).thenReturn(Timestamp.from(NOW));
    when(rs.getTimestamp("opened_at")).thenReturn(Timestamp.from(NOW.plusSeconds(1)));
    when(rs.getTimestamp("expires_at")).thenReturn(Timestamp.from(NOW.plusSeconds(3600)));
    when(rs.getLong("promotion_id")).thenReturn(9L);
    when(rs.getString("attributes_json")).thenReturn("{\"job\":\"42\"}");
    when(jsonColumns.read("{\"job\":\"42\"}")).thenReturn(Map.of("job", "42"));
    return rs;
  }

  private ResultSet repositoryRow() throws SQLException {
    ResultSet rs = mock(ResultSet.class);
    when(rs.getLong("session_id")).thenReturn(11L);
    when(rs.getLong("repository_id")).thenReturn(3L);
    when(rs.getString("format")).thenReturn("maven2");
    when(rs.getTimestamp("created_at")).thenReturn(Timestamp.from(NOW));
    return rs;
  }

  private ResultSet itemRow() throws SQLException {
    ResultSet rs = mock(ResultSet.class);
    when(rs.getLong("id")).thenReturn(21L);
    when(rs.getLong("session_id")).thenReturn(11L);
    when(rs.getLong("repository_id")).thenReturn(3L);
    when(rs.getString("format")).thenReturn("npm");
    when(rs.getString("logical_path")).thenReturn("com/acme/app/1.0/app-1.0.tgz");
    when(rs.getBytes("logical_path_hash")).thenReturn(LOGICAL_PATH_HASH);
    when(rs.getString("action")).thenReturn("ADD");
    when(rs.getString("status")).thenReturn("STAGED");
    when(rs.getLong("blob_store_id")).thenReturn(5L);
    when(rs.getLong("asset_blob_id")).thenReturn(6L);
    when(rs.getString("content_type")).thenReturn("application/octet-stream");
    when(rs.getLong("size")).thenReturn(1024L);
    when(rs.getString("sha256")).thenReturn("sha256-value");
    when(rs.getString("md5")).thenReturn("md5-value");
    when(rs.getString("sha1")).thenReturn("sha1-value");
    when(rs.getString("source_path")).thenReturn("/tmp/source.tgz");
    when(rs.getString("expected_sha256")).thenReturn("expected-sha256");
    when(rs.getLong("expected_size")).thenReturn(2048L);
    when(rs.getString("attributes_json")).thenReturn("{\"origin\":\"cli\"}");
    when(rs.getTimestamp("created_at")).thenReturn(Timestamp.from(NOW));
    when(rs.getTimestamp("updated_at")).thenReturn(Timestamp.from(NOW.plusSeconds(5)));
    when(jsonColumns.read("{\"origin\":\"cli\"}")).thenReturn(Map.of("origin", "cli"));
    return rs;
  }

  private ResultSet groupChangeRow(Integer position) throws SQLException {
    ResultSet rs = mock(ResultSet.class);
    when(rs.getLong("id")).thenReturn(31L);
    when(rs.getLong("session_id")).thenReturn(11L);
    when(rs.getLong("group_repository_id")).thenReturn(3L);
    when(rs.getLong("member_repository_id")).thenReturn(7L);
    when(rs.getString("action")).thenReturn("ADD");
    when(rs.getObject("position")).thenReturn(position);
    if (position != null) {
      when(rs.getInt("position")).thenReturn(position);
    }
    when(rs.getString("status")).thenReturn("PENDING");
    when(rs.getTimestamp("created_at")).thenReturn(Timestamp.from(NOW));
    when(rs.getTimestamp("updated_at")).thenReturn(Timestamp.from(NOW.plusSeconds(5)));
    return rs;
  }

  private ResultSet promotionRow() throws SQLException {
    ResultSet rs = mock(ResultSet.class);
    when(rs.getLong("id")).thenReturn(51L);
    when(rs.getLong("session_id")).thenReturn(11L);
    when(rs.getString("state")).thenReturn("RUNNING");
    when(rs.getString("fence_token")).thenReturn("fence-1");
    when(rs.getString("manifest_sha256")).thenReturn("manifest-sha");
    when(rs.getString("report_json")).thenReturn("{\"ok\":true}");
    when(rs.getTimestamp("started_at")).thenReturn(Timestamp.from(NOW));
    when(rs.getTimestamp("created_at")).thenReturn(Timestamp.from(NOW));
    when(jsonColumns.read("{\"ok\":true}")).thenReturn(Map.of("ok", true));
    return rs;
  }

  private static ResultSet countRow(long sessionId, long count) {
    ResultSet rs = mock(ResultSet.class);
    try {
      when(rs.getLong(1)).thenReturn(sessionId);
      when(rs.getLong(2)).thenReturn(count);
    } catch (SQLException failure) {
      throw new AssertionError(failure);
    }
    return rs;
  }
}
