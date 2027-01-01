package com.github.klboke.kkrepo.server.kkquality;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.persistence.jdbc.api.BlobStoreDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.KkQualityDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.KkQualityDao.Analysis;
import com.github.klboke.kkrepo.persistence.jdbc.api.KkQualityDao.Branch;
import com.github.klboke.kkrepo.persistence.jdbc.api.KkQualityDao.Issue;
import com.github.klboke.kkrepo.persistence.jdbc.api.KkQualityDao.Project;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.BlobStoreRecord;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import java.io.InputStream;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

class KkQualityIngestionServiceTest {
  private static final Instant CREATED = Instant.parse("2026-01-01T00:00:00Z");
  private static final String SARIF = """
      {"version":"2.1.0","runs":[{
        "tool":{"driver":{"name":"Semgrep","rules":[
          {"id":"java.lang.security.audit.xss","name":"XSS","shortDescription":{"text":"XSS"},
           "properties":{"tags":["security","external/cwe/cwe-079"],
                         "security-severity":"8.5"}}]}},
        "results":[{"ruleId":"java.lang.security.audit.xss","level":"error",
          "message":{"text":"Reflected XSS"},
          "locations":[{"physicalLocation":{"artifactLocation":{"uri":"src/App.java"},
                                            "region":{"startLine":42,"endLine":45}}}]}]}]}
      """;

  private static final String SARIF_TWO_ISSUES = """
      {"version":"2.1.0","runs":[{
        "tool":{"driver":{"name":"eslint","rules":[{"id":"a"},{"id":"b"}]}},
        "results":[
          {"ruleId":"a","message":{"text":"first"},
           "locations":[{"physicalLocation":{"artifactLocation":{"uri":"a.ts"}}}]},
          {"ruleId":"b","message":{"text":"second"},
           "locations":[{"physicalLocation":{"artifactLocation":{"uri":"b.ts"}}}]}]}]}
      """;

  /** The same engine, rule, file and message at two distinct lines of one report. */
  private static final String SARIF_DUPLICATE_OCCURRENCES = """
      {"version":"2.1.0","runs":[{
        "tool":{"driver":{"name":"Semgrep","rules":[{"id":"dup.rule"}]}},
        "results":[
          {"ruleId":"dup.rule","message":{"text":"same message"},
           "locations":[{"physicalLocation":{"artifactLocation":{"uri":"src/Dup.java"},
                                             "region":{"startLine":12,"endLine":14}}}]},
          {"ruleId":"dup.rule","message":{"text":"same message"},
           "locations":[{"physicalLocation":{"artifactLocation":{"uri":"src/Dup.java"},
                                             "region":{"startLine":32,"endLine":34}}}]}]}]}
      """;

  private KkQualityDao dao;
  private BlobStoreDao blobStores;
  private BlobStorage storage;
  private ObjectMapper objectMapper;
  private KkQualityProperties properties;
  private KkQualityIngestionService service;

  @BeforeEach
  void setUp() {
    dao = mock(KkQualityDao.class);
    blobStores = mock(BlobStoreDao.class);
    BlobStorageRegistry storages = mock(BlobStorageRegistry.class);
    storage = mock(BlobStorage.class);
    objectMapper = new ObjectMapper();
    properties = new KkQualityProperties();

    PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    when(transactionManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
    TransactionTemplate transactions = new TransactionTemplate(transactionManager);

    when(blobStores.list()).thenReturn(List.of(
        new BlobStoreRecord(1L, "default", "S3", null, null, "bucket", null, Map.of())));
    when(storages.forBlobStoreId(1L)).thenReturn(storage);
    when(storage.put(anyString(), anyString(), any(InputStream.class), anyLong(), anyString()))
        .thenAnswer(invocation -> new BlobReference(
            "bucket", invocation.getArgument(1), invocation.getArgument(4),
            invocation.getArgument(3)));

    service = new KkQualityIngestionService(
        dao, blobStores, storages, objectMapper, properties, transactions);
  }

  /** The controller resolves the tenant before calling the service; these tests bind none. */
  private KkQualityIngestionService.AnalysisStatusView ingest(
      KkQualityIngestionService.IngestRequest request) {
    return service.ingest(request, null);
  }

  private KkQualityIngestionService.AnalysisStatusView ingestWithRepository(
      KkQualityIngestionService.IngestRequest request, Long repositoryId) {
    return service.ingest(request, repositoryId);
  }

  @Test
  void ingestNormalizesSarifAndRecordsOneOccurrence() {
    stubProjectAndBranch();
    when(dao.lockBranch(9L)).thenReturn(true);
    when(dao.findLatestAnalysis(5L, 9L)).thenReturn(Optional.empty());
    when(dao.insertAnalysis(any())).thenReturn(11L);
    when(dao.listBranchIssues(5L, 9L)).thenReturn(List.of());
    when(dao.insertIssue(
        anyLong(), anyLong(), anyString(), anyLong(), anyString(), any(), any(), anyString(),
        anyString(), anyString(), anyString(), anyString(), any())).thenReturn(21L);
    when(dao.countNewIssues(5L, 9L, 11L)).thenReturn(1L);
    when(dao.findAnalysis(11L)).thenReturn(Optional.of(analysis(11L, 1, 1)));

    KkQualityIngestionService.AnalysisStatusView view = ingest(request(SARIF));

    assertEquals("COMPLETE", view.status());
    assertEquals(1, view.issueCount());
    assertEquals(1, view.newIssueCount());
    assertEquals("main", view.branch());
    verify(dao).closeUnseenIssues(eq(5L), eq(9L), eq(11L), eq(java.util.Set.of("Semgrep")), any());
    verify(dao).insertOccurrence(eq(21L), eq(11L), eq(42), eq(45), anyString(), any());
    verify(dao).upsertRule(
        eq("Semgrep"), eq("java.lang.security.audit.xss"), eq("XSS"), eq("CRITICAL"), any(),
        any(), any(), any());
    verify(dao).completeAnalysis(eq(11L), eq(1), eq(1), anyString(), any());
    verify(dao).replaceMeasures(eq(11L), any());
  }

  @Test
  void resubmittingTheSameDocumentReturnsTheExistingAnalysis() {
    stubProjectAndBranch();
    when(dao.lockBranch(9L)).thenReturn(true);
    when(dao.findLatestAnalysis(5L, 9L)).thenReturn(Optional.of(analysis(11L, 1, 1)));

    KkQualityIngestionService.AnalysisStatusView view = ingest(request(SARIF));

    assertEquals("analysis-11", view.analysisId());
    verify(dao, never()).insertAnalysis(any());
    verify(storage, never()).put(
        anyString(), anyString(), any(InputStream.class), anyLong(), anyString());
  }

  @Test
  void secondAnalysisOfUnchangedTreeObservesInsteadOfDuplicating() {
    stubProjectAndBranch();
    when(dao.lockBranch(9L)).thenReturn(true);
    when(dao.findLatestAnalysis(5L, 9L)).thenReturn(Optional.empty());
    when(dao.insertAnalysis(any())).thenReturn(12L);
    String fingerprint = KkQualityIngestionService.fingerprint(
        "Semgrep", "java.lang.security.audit.xss", "src/App.java", "Reflected XSS");
    when(dao.listBranchIssues(5L, 9L)).thenReturn(List.of(new Issue(
        30L, 5L, 9L, fingerprint, 11L, "src/App.java", 41, 44, "Semgrep",
        "java.lang.security.audit.xss", "CRITICAL", "VULNERABILITY", "Reflected XSS", "OPEN",
        null, null, CREATED, CREATED, null)));
    when(dao.countNewIssues(5L, 9L, 12L)).thenReturn(0L);
    when(dao.findAnalysis(12L)).thenReturn(Optional.of(analysis(12L, 1, 0)));

    KkQualityIngestionService.AnalysisStatusView view = ingest(request(SARIF));

    assertEquals(0, view.newIssueCount());
    verify(dao, never()).insertIssue(
        anyLong(), anyLong(), anyString(), anyLong(), anyString(), any(), any(), anyString(),
        anyString(), anyString(), anyString(), anyString(), any());
    verify(dao).observeIssue(
        eq(30L), eq(12L), eq("src/App.java"), eq(42), eq(45), eq("CRITICAL"), eq("VULNERABILITY"),
        eq("Reflected XSS"), any());
    verify(dao).insertOccurrence(eq(30L), eq(12L), eq(42), eq(45), anyString(), any());
  }

  @Test
  void duplicateOccurrencesInOneReportStayDistinctIssues() {
    stubProjectAndBranch();
    when(dao.lockBranch(9L)).thenReturn(true);
    when(dao.findLatestAnalysis(5L, 9L)).thenReturn(Optional.empty());
    when(dao.insertAnalysis(any())).thenReturn(11L);
    when(dao.listBranchIssues(5L, 9L)).thenReturn(List.of());
    when(dao.insertIssue(
        anyLong(), anyLong(), anyString(), anyLong(), anyString(), any(), any(), anyString(),
        anyString(), anyString(), anyString(), anyString(), any())).thenReturn(21L, 22L);
    when(dao.countNewIssues(5L, 9L, 11L)).thenReturn(2L);
    when(dao.findAnalysis(11L)).thenReturn(Optional.of(analysis(11L, 2, 2)));

    KkQualityIngestionService.AnalysisStatusView view = ingest(request(SARIF_DUPLICATE_OCCURRENCES));

    assertEquals("COMPLETE", view.status());
    assertEquals(2, view.issueCount());
    org.mockito.ArgumentCaptor<String> keys = org.mockito.ArgumentCaptor.forClass(String.class);
    org.mockito.ArgumentCaptor<Integer> lines = org.mockito.ArgumentCaptor.forClass(Integer.class);
    verify(dao, org.mockito.Mockito.times(2)).insertIssue(
        eq(5L), eq(9L), keys.capture(), eq(11L), eq("src/Dup.java"), lines.capture(),
        lines.capture(), eq("Semgrep"), eq("dup.rule"), any(), any(), eq("same message"), any());
    assertNotEquals(keys.getAllValues().get(0), keys.getAllValues().get(1));
    assertEquals(List.of(12, 14, 32, 34), lines.getAllValues());
    verify(dao).insertOccurrence(eq(21L), eq(11L), eq(12), eq(14), anyString(), any());
    verify(dao).insertOccurrence(eq(22L), eq(11L), eq(32), eq(34), anyString(), any());
  }

  @Test
  void resubmittingTheSameReportWithDuplicatesDoesNotMultiplyFindings() {
    stubProjectAndBranch();
    when(dao.lockBranch(9L)).thenReturn(true);
    when(dao.findLatestAnalysis(5L, 9L)).thenReturn(Optional.empty());
    when(dao.insertAnalysis(any())).thenReturn(11L, 12L);
    when(dao.listBranchIssues(5L, 9L)).thenReturn(List.of());
    when(dao.insertIssue(
        anyLong(), anyLong(), anyString(), anyLong(), anyString(), any(), any(), anyString(),
        anyString(), anyString(), anyString(), anyString(), any())).thenReturn(21L, 22L);
    when(dao.countNewIssues(5L, 9L, 11L)).thenReturn(2L);
    when(dao.findAnalysis(11L)).thenReturn(Optional.of(analysis(11L, 2, 2)));

    ingest(request(SARIF_DUPLICATE_OCCURRENCES));

    // The same document arrives again as a fresh analysis (e.g. CI re-ran on an older branch head);
    // both occurrences must be recognized as the issues the first pass created.
    org.mockito.ArgumentCaptor<String> keys = org.mockito.ArgumentCaptor.forClass(String.class);
    org.mockito.Mockito.verify(dao, org.mockito.Mockito.times(2)).insertIssue(
        anyLong(), anyLong(), keys.capture(), anyLong(), any(), any(), any(), any(), any(),
        any(), any(), any(), any());
    when(dao.countNewIssues(5L, 9L, 12L)).thenReturn(0L);
    when(dao.findAnalysis(12L)).thenReturn(Optional.of(analysis(12L, 2, 0)));
    when(dao.listBranchIssues(5L, 9L)).thenReturn(List.of(
        new Issue(21L, 5L, 9L, keys.getAllValues().get(0), 11L, "src/Dup.java", 12, 14, "Semgrep",
            "dup.rule", "MAJOR", "CODE_SMELL", "same message", "OPEN", null, null, CREATED,
            CREATED, null),
        new Issue(22L, 5L, 9L, keys.getAllValues().get(1), 11L, "src/Dup.java", 32, 34, "Semgrep",
            "dup.rule", "MAJOR", "CODE_SMELL", "same message", "OPEN", null, null, CREATED,
            CREATED, null)));

    KkQualityIngestionService.AnalysisStatusView second = ingest(request(SARIF_DUPLICATE_OCCURRENCES));

    assertEquals(0, second.newIssueCount());
    verify(dao).observeIssue(
        eq(21L), eq(12L), eq("src/Dup.java"), eq(12), eq(14), any(), any(), any(), any());
    verify(dao).observeIssue(
        eq(22L), eq(12L), eq("src/Dup.java"), eq(32), eq(34), any(), any(), any(), any());
    // Two issues created in the first pass, two occurrences observed in the second: never four.
    verify(dao, org.mockito.Mockito.times(4)).insertOccurrence(
        anyLong(), anyLong(), any(), any(), anyString(), any());
    org.mockito.Mockito.verify(dao, org.mockito.Mockito.times(2)).insertIssue(
        anyLong(), anyLong(), anyString(), anyLong(), anyString(), any(), any(), anyString(),
        anyString(), anyString(), anyString(), anyString(), any());
  }

  @Test
  void anIndependentAnalyzerReportDoesNotCloseOtherAnalyzersIssues() {
    stubProjectAndBranch();
    when(dao.lockBranch(9L)).thenReturn(true);
    when(dao.findLatestAnalysis(5L, 9L)).thenReturn(Optional.empty());
    when(dao.insertAnalysis(any())).thenReturn(11L);
    when(dao.listBranchIssues(5L, 9L)).thenReturn(List.of());
    when(dao.insertIssue(
        anyLong(), anyLong(), anyString(), anyLong(), anyString(), any(), any(), anyString(),
        anyString(), anyString(), anyString(), anyString(), any())).thenReturn(21L);
    when(dao.countNewIssues(5L, 9L, 11L)).thenReturn(2L);
    when(dao.findAnalysis(11L)).thenReturn(Optional.of(analysis(11L, 2, 2)));

    ingest(request(SARIF_TWO_ISSUES));

    // The ESLint-only report's closure scope is exactly the analyzer it reports: nothing else may
    // be reconciled by it (the SQL-side guarantee is covered by the JDBC contract test).
    verify(dao).closeUnseenIssues(eq(5L), eq(9L), eq(11L), eq(java.util.Set.of("eslint")), any());
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
      // A clean run closes what it no longer reports, even without any rule metadata.
      "`\"results\":[]` | true",
      "`\"results\":[],\"invocations\":[{\"executionSuccessful\":true}]` | true",
      // Neither a run without results nor a failed one says that a finding is gone.
      "`\"invocations\":[]` | false",
      "`\"results\":null` | false",
      "`\"results\":[],\"invocations\":[{\"executionSuccessful\":false}]` | false"})
  void onlyACompletedRunReconcilesItsAnalyzer(String run, boolean reconciles) {
    stubProjectAndBranch();
    when(dao.lockBranch(9L)).thenReturn(true);
    when(dao.findLatestAnalysis(5L, 9L)).thenReturn(Optional.empty());
    when(dao.insertAnalysis(any())).thenReturn(11L);
    when(dao.findAnalysis(11L)).thenReturn(Optional.of(analysis(11L, 0, 0)));

    ingest(request("{\"version\":\"2.1.0\",\"runs\":[{\"tool\":{\"driver\":{\"name\":\"Semgrep\"}},"
        + run + "}]}"));

    verify(dao).closeUnseenIssues(eq(5L), eq(9L), eq(11L),
        eq(reconciles ? java.util.Set.of("Semgrep") : java.util.Set.of()), any());
  }

  @Test
  void fingerprintIsStableForWhitespaceButSensitiveToLocationAndRule() {
    String base = KkQualityIngestionService.fingerprint(
        "eslint", "no-unused-vars", "src/a.ts", "unused variable");
    String padded = KkQualityIngestionService.fingerprint(
        "eslint", "no-unused-vars", "src/a.ts", "  unused variable  ");
    String otherFile = KkQualityIngestionService.fingerprint(
        "eslint", "no-unused-vars", "src/b.ts", "unused variable");
    String otherRule = KkQualityIngestionService.fingerprint(
        "eslint", "no-undef", "src/a.ts", "unused variable");

    assertEquals(base, padded);
    assertNotEquals(base, otherFile);
    assertNotEquals(base, otherRule);
    assertEquals(64, base.length());

    // Repeated findings of one identity within a report get distinct keys per occurrence, while
    // the first occurrence keeps the plain base key (so already-ingested keys stay valid).
    assertEquals(base, KkQualityIngestionService.fingerprint(
        "eslint", "no-unused-vars", "src/a.ts", "unused variable", 0));
    assertNotEquals(base, KkQualityIngestionService.fingerprint(
        "eslint", "no-unused-vars", "src/a.ts", "unused variable", 1));
    assertNotEquals(
        KkQualityIngestionService.fingerprint(
            "eslint", "no-unused-vars", "src/a.ts", "unused variable", 1),
        KkQualityIngestionService.fingerprint(
            "eslint", "no-unused-vars", "src/a.ts", "unused variable", 2));
    assertEquals(64, KkQualityIngestionService.fingerprint(
        "eslint", "no-unused-vars", "src/a.ts", "unused variable", 1).length());
  }

  @Test
  void rejectsMissingProject() {
    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> ingest(new KkQualityIngestionService.IngestRequest(
            " ", null, "main", null, null, objectMapper.readTree(SARIF))));
    assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
  }

  @Test
  void refusesToWriteIntoAProjectBoundToAnotherRepository() {
    // The project already belongs to repository 3; a caller authorized for repository 4 must not be
    // able to rebind it or write into it.
    when(dao.findProjectByKey("orders")).thenReturn(Optional.of(
        new Project(5L, "ext-5", "orders", "Orders", null, "private", 3L, CREATED, CREATED)));

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> service.ingest(request(SARIF), 4L));

    assertEquals(HttpStatus.FORBIDDEN, error.getStatusCode());
    verify(dao, never()).bindRepository(anyLong(), anyLong(), any());
    verify(dao, never()).insertAnalysis(any());
  }

  @Test
  void bindsAnUnboundProjectToTheAuthorizedRepository() {
    when(dao.findProjectByKey("orders")).thenReturn(Optional.of(
        new Project(5L, "ext-5", "orders", "Orders", null, "private", null, CREATED, CREATED)));
    when(dao.findProject(5L)).thenReturn(Optional.of(
        new Project(5L, "ext-5", "orders", "Orders", null, "private", 4L, CREATED, CREATED)));
    when(dao.findBranch(5L, "main"))
        .thenReturn(Optional.of(new Branch(9L, 5L, "main", true, CREATED)));
    when(dao.lockBranch(9L)).thenReturn(true);
    when(dao.findLatestAnalysis(5L, 9L)).thenReturn(Optional.of(analysis(11L, 1, 1)));

    ingestWithRepository(request(SARIF), 4L);

    verify(dao).bindRepository(eq(5L), eq(4L), any());
  }

  @Test
  void rejectsDocumentsWithoutRuns() {
    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> ingest(request("{\"version\":\"2.1.0\"}")));
    assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
  }

  @Test
  void rejectsUnsupportedSarifVersions() {
    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> ingest(request("{\"version\":\"1.0\",\"runs\":[]}")));
    assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
  }

  @Test
  void rejectsOversizedDocuments() {
    properties.setMaxSarifBytes(1024);
    String padded = SARIF.replace("2.1.0", "2.1.0" + " ".repeat(2048));
    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> ingest(request(padded)));
    assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, error.getStatusCode());
  }

  @Test
  void rejectsTooManyIssues() {
    properties.setMaxIssues(1);
    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> ingest(request(SARIF_TWO_ISSUES)));
    assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, error.getStatusCode());
  }

  @Test
  void aConcurrentDuplicateKeyRetriesTheWholeTransactionOnce() {
    stubProjectAndBranch();
    when(dao.lockBranch(9L)).thenReturn(true);
    when(dao.findLatestAnalysis(5L, 9L)).thenReturn(Optional.empty());
    when(dao.insertAnalysis(any())).thenReturn(11L);
    when(dao.listBranchIssues(5L, 9L))
        .thenThrow(new org.springframework.dao.DuplicateKeyException("concurrent rule"))
        .thenReturn(List.of());
    when(dao.countNewIssues(5L, 9L, 11L)).thenReturn(0L);
    when(dao.findAnalysis(11L)).thenReturn(Optional.of(analysis(11L, 0, 0)));

    var view = ingest(request(SARIF));

    assertEquals("COMPLETE", view.status());
    verify(dao, org.mockito.Mockito.times(2)).insertAnalysis(any());
    verify(dao, org.mockito.Mockito.times(2)).listBranchIssues(5L, 9L);
  }

  @Test
  void nullRequestsAreRejected() {
    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> service.ingest(null, null));
    assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
  }

  @Test
  void aBranchThatDisappearsUnderTheLockIsNotFound() {
    stubProjectAndBranch();
    when(dao.lockBranch(9L)).thenReturn(false);

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> ingest(request(SARIF)));
    assertEquals(HttpStatus.NOT_FOUND, error.getStatusCode());
  }

  @Test
  void projectsAndBranchesAreCreatedWhenAbsent() {
    when(dao.findProjectByKey("orders")).thenReturn(Optional.empty());
    when(dao.insertProject(anyString(), eq("orders"), eq("Orders"), eq(null), eq("private"),
        eq(null), any())).thenReturn(5L);
    when(dao.findProject(5L)).thenReturn(Optional.of(
        new Project(5L, "ext-5", "orders", "Orders", null, "private", null, CREATED, CREATED)));
    when(dao.findBranch(5L, "main")).thenReturn(Optional.empty());
    when(dao.insertBranch(eq(5L), eq("main"), eq(true), any())).thenReturn(9L);
    when(dao.lockBranch(9L)).thenReturn(true);
    when(dao.findLatestAnalysis(5L, 9L)).thenReturn(Optional.of(analysis(11L, 1, 1)));

    var view = ingest(request(SARIF));

    assertEquals("analysis-11", view.analysisId());
    verify(dao).insertProject(anyString(), eq("orders"), eq("Orders"), eq(null), eq("private"),
        eq(null), any());
    verify(dao).insertBranch(eq(5L), eq("main"), eq(true), any());
  }

  @Test
  void missingBlobStoresAndRejectedDigestsFailIngestion() {
    stubProjectAndBranch();
    when(dao.lockBranch(9L)).thenReturn(true);
    when(dao.findLatestAnalysis(5L, 9L)).thenReturn(Optional.empty());
    when(blobStores.list()).thenReturn(List.of());

    assertEquals(IllegalStateException.class, assertThrows(IllegalStateException.class,
        () -> ingest(request(SARIF))).getClass());

    when(blobStores.list()).thenReturn(List.of(
        new BlobStoreRecord(1L, "default", "S3", null, null, "bucket", null, Map.of())));
    when(storage.put(anyString(), anyString(), any(InputStream.class), anyLong(), anyString()))
        .thenReturn(new BlobReference("bucket", "key", "different", 1));
    assertEquals(IllegalStateException.class, assertThrows(IllegalStateException.class,
        () -> ingest(request(SARIF))).getClass());
  }

  @Test
  void sarifDocumentsMustBeObjectsOrValidJsonText() {
    assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
        () -> ingest(new KkQualityIngestionService.IngestRequest(
            "orders", null, "main", null, null, null))).getStatusCode());

    var invalid = objectMapper.getNodeFactory().textNode("not json");
    assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
        () -> ingest(new KkQualityIngestionService.IngestRequest(
            "orders", null, "main", null, null, invalid))).getStatusCode());
  }

  @Test
  void parsingSkipsIncompleteEntriesAndCoversEverySeverity() throws Exception {
    stubProjectAndBranch();
    when(dao.lockBranch(9L)).thenReturn(true);
    when(dao.findLatestAnalysis(5L, 9L)).thenReturn(Optional.empty());
    when(dao.insertAnalysis(any())).thenReturn(11L);
    when(dao.listBranchIssues(5L, 9L)).thenReturn(List.of());
    when(dao.countNewIssues(5L, 9L, 11L)).thenReturn(0L);
    when(dao.findAnalysis(11L)).thenReturn(Optional.of(analysis(11L, 5, 0)));
    String sarif = """
        {"version":"2.1.0","runs":[{
          "tool":{"driver":{"name":"custom","rules":[
            {"id":""},
            {"id":"r1","properties":{"security-severity":"9.5"}},
            {"id":"r2","properties":{"security-severity":"5.0"}},
            {"id":"r3","properties":{"security-severity":"2.0"}},
            {"id":"r4","properties":{"security-severity":"0.5"}},
            {"id":"r5","properties":{"security-severity":"bogus"}},
            {"id":"r6","properties":{"tags":["bug"]}}]}},
          "results":[
            {"ruleId":"r1","message":{"text":""},"locations":[]},
            {"ruleId":"r2","level":"warning","locations":[{"physicalLocation":{"artifactLocation":{"uri":"a.ts"}}}]},
            {"ruleId":"r3","level":"note","locations":[{"physicalLocation":{"artifactLocation":{"uri":"b.ts"}}}]},
            {"ruleId":"r4","level":"none","locations":[{"physicalLocation":{"artifactLocation":{"uri":"c.ts"}}}]},
            {"ruleId":"r5","level":"unknown","locations":[{"physicalLocation":{"artifactLocation":{"uri":"d.ts"}}}]},
            {"ruleId":"r6","level":"error","locations":[{"physicalLocation":{"artifactLocation":{"uri":"e.ts"}}}]},
            {"ruleId":"missing","locations":[{"physicalLocation":{"artifactLocation":{"uri":"f.ts"}}}]}
          ]}]}
        """;

    var view = ingest(request(sarif));

    assertEquals("COMPLETE", view.status());
    assertEquals(5, view.issueCount());
    verify(dao, org.mockito.Mockito.times(6)).upsertRule(
        anyString(), anyString(), anyString(), anyString(), any(), any(), any(), any());
  }

  @Test
  void staticCatalogsExposeTheNormalizedOrders() {
    assertEquals(List.of("BLOCKER", "CRITICAL", "MAJOR", "MINOR", "INFO"),
        KkQualityIngestionService.severities());
    assertEquals(List.of("BUG", "VULNERABILITY", "CODE_SMELL"),
        KkQualityIngestionService.types());
    assertEquals(0, KkQualityIngestionService.severityRank("BLOCKER"));
    assertEquals(5, KkQualityIngestionService.severityRank(null));
    assertEquals(5, KkQualityIngestionService.severityRank("unknown"));
  }

  private KkQualityIngestionService.IngestRequest request(String sarif) {
    try {
      return new KkQualityIngestionService.IngestRequest(
          "orders", "Orders", "main", "rev-1", null, objectMapper.readTree(sarif));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private void stubProjectAndBranch() {
    when(dao.findProjectByKey("orders")).thenReturn(Optional.of(
        new Project(5L, "ext-5", "orders", "Orders", null, "private", null, CREATED, CREATED)));
    when(dao.findBranch(5L, "main"))
        .thenReturn(Optional.of(new Branch(9L, 5L, "main", true, CREATED)));
  }

  private static Analysis analysis(long id, int issues, int newIssues) {
    return new Analysis(
        id, 5L, 9L, "analysis-" + id, "COMPLETE", "rev-1", sha(SARIF), issues, newIssues, CREATED,
        CREATED, CREATED, null);
  }

  /** Mirrors the service: the digest is over the serialized tree, not the raw request bytes. */
  private static String sha(String document) {
    try {
      ObjectMapper mapper = new ObjectMapper();
      JsonNode node = mapper.readTree(document);
      byte[] bytes = mapper.writeValueAsBytes(node);
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
