package com.github.klboke.kkrepo.server.kkquality;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class KkQualityPropertiesTest {

  @Test
  void defaultsAreSafeAndSettersClampOrNormalize() {
    KkQualityProperties properties = new KkQualityProperties();
    assertTrue(properties.isEnabled());
    properties.setEnabled(false);
    assertFalse(properties.isEnabled());

    properties.setMaxSarifBytes(1);
    assertEquals(1024, properties.getMaxSarifBytes());
    properties.setMaxIssues(0);
    assertEquals(1, properties.getMaxIssues());

    properties.setBlobRepository("  ");
    assertEquals("kkquality", properties.getBlobRepository());
    properties.setBlobRepository(" custom ");
    assertEquals("custom", properties.getBlobRepository());

    properties.setSarifPathPrefix(null);
    assertEquals(".kkrepo/kkquality/sarif/", properties.getSarifPathPrefix());
    properties.setSarifPathPrefix(" prefix/ ");
    assertEquals("prefix/", properties.getSarifPathPrefix());
  }
}
