package com.github.klboke.kkrepo.server.kkquality;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.persistence.jdbc.api.KkQualityDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.KkQualityDao.Analysis;
import com.github.klboke.kkrepo.persistence.jdbc.api.KkQualityDao.Measure;
import com.github.klboke.kkrepo.persistence.jdbc.api.KkQualityDao.QualityGate;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class KkQualityGateServiceTest {
  private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

  private KkQualityDao dao;
  private KkQualityGateService service;

  @BeforeEach
  void setUp() {
    dao = mock(KkQualityDao.class);
    service = new KkQualityGateService(dao);
  }

  @Test
  void missingGateOrAnalysisReportsNone() {
    when(dao.findQualityGateForProject(1L)).thenReturn(Optional.empty());
    assertEquals("NONE", service.evaluate(1L, 2L).status());
    assertNull(service.evaluate(1L, 2L).analysisId());
  }

  @Test
  void onlyCompletedAnalysesContributeMeasures() {
    when(dao.findLatestAnalysis(1L, 2L)).thenReturn(Optional.of(analysis("RUNNING")));
    when(dao.findQualityGateForProject(1L)).thenReturn(Optional.of(gate(List.of())));

    var status = service.evaluate(1L, 2L);

    assertEquals("OK", status.status());
    assertTrue(service.measuresOf(Optional.empty()).isEmpty());
  }

  @Test
  void everyOperatorIsEvaluatedAndMalformedConditionsAreIgnored() {
    when(dao.findLatestAnalysis(1L, 2L)).thenReturn(Optional.of(analysis("COMPLETE")));
    when(dao.listMeasures(10L)).thenReturn(List.of(
        new Measure(10L, "coverage", new BigDecimal("80.0"), null),
        new Measure(10L, "text-only", null, "n/a")));
    when(dao.findQualityGateForProject(1L)).thenReturn(Optional.of(gate(List.of(
        Map.of("metric", "coverage", "operator", "GT", "value", 90),
        Map.of("metric", "coverage", "operator", "LT", "value", 90),
        Map.of("metric", "bugs", "operator", "EQ", "value", 0),
        Map.of("metric", "coverage", "operator", "NE", "value", 80),
        Map.of("metric", "coverage", "operator", "UNKNOWN", "value", 80),
        Map.of("operator", "GT", "value", 1),
        Map.of("metric", "coverage", "operator", "GT", "value", "not-a-number")))));

    var status = service.evaluate(1L, 2L);

    assertEquals("ERROR", status.status());
    assertEquals(6, status.conditions().size());
    assertEquals("GT", status.conditions().get(0).comparator());
    assertEquals("OK", status.conditions().get(0).status());
    assertEquals("ERROR", status.conditions().get(1).status());
    assertEquals("80", status.conditions().get(1).actualValue());
    assertEquals("90", status.conditions().get(1).errorThreshold());
    assertNull(status.conditions().get(2).actualValue());
    assertEquals("", status.conditions().get(4).comparator());
    assertNull(status.conditions().get(5).errorThreshold());
  }

  private static Analysis analysis(String status) {
    return new Analysis(10L, 1L, 2L, "analysis-1", status, "rev", "sha", 2, 1,
        NOW, NOW, NOW, null);
  }

  private static QualityGate gate(List<Map<String, Object>> conditions) {
    return new QualityGate(1L, null, "gate-ext", "Gate", conditions, true, NOW, NOW);
  }
}
