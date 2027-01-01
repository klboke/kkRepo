package com.github.klboke.kkrepo.server.kkguard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class KkGuardPropertiesTest {

  @Test
  void topLevelSettingsAreMutableAndSizeIsClamped() {
    KkGuardProperties properties = new KkGuardProperties();
    assertTrue(properties.isEnabled());
    properties.setEnabled(false);
    assertFalse(properties.isEnabled());

    properties.setMaxSbomBytes(1);
    assertEquals(1024, properties.getMaxSbomBytes());
    properties.setMaxSbomBytes(4096);
    assertEquals(4096, properties.getMaxSbomBytes());
  }

  @Test
  void dependencyTrackSettingsTrimEmptyValuesAndKeepUsableDefaults() {
    KkGuardProperties.DependencyTrack settings = new KkGuardProperties().getDependencyTrack();
    assertFalse(settings.isConfigured());

    settings.setUrl("  https://dtrack.example  ");
    settings.setApiKey("  key  ");
    assertEquals("https://dtrack.example", settings.getUrl());
    assertEquals("key", settings.getApiKey());
    assertTrue(settings.isConfigured());

    settings.setUrl(null);
    settings.setApiKey(null);
    assertEquals("", settings.getUrl());
    assertEquals("", settings.getApiKey());
    assertFalse(settings.isConfigured());

    settings.setProjectVersionTemplate("  ");
    assertEquals("{sourceId}", settings.getProjectVersionTemplate());
    settings.setProjectVersionTemplate(" {publicId} ");
    assertEquals("{publicId}", settings.getProjectVersionTemplate());

    settings.setPollInterval(null);
    assertEquals(Duration.ofSeconds(30), settings.getPollInterval());
    settings.setPollInterval(Duration.ofSeconds(5));
    assertEquals(Duration.ofSeconds(5), settings.getPollInterval());

    settings.setPollTimeout(null);
    assertEquals(Duration.ofMinutes(15), settings.getPollTimeout());
    settings.setPollTimeout(Duration.ofMinutes(1));
    assertEquals(Duration.ofMinutes(1), settings.getPollTimeout());

    settings.setConnectTimeout(null);
    assertEquals(Duration.ofSeconds(10), settings.getConnectTimeout());
    settings.setConnectTimeout(Duration.ofSeconds(2));
    assertEquals(Duration.ofSeconds(2), settings.getConnectTimeout());

    settings.setRequestTimeout(null);
    assertEquals(Duration.ofSeconds(30), settings.getRequestTimeout());
    settings.setRequestTimeout(Duration.ofSeconds(3));
    assertEquals(Duration.ofSeconds(3), settings.getRequestTimeout());

    settings.setAutoCreateProjects(false);
    assertFalse(settings.isAutoCreateProjects());
    settings.setVerifyTls(false);
    assertFalse(settings.isVerifyTls());
    settings.setMaxFindings(0);
    assertEquals(1, settings.getMaxFindings());
    settings.setMaxFindings(50);
    assertEquals(50, settings.getMaxFindings());
  }

  @Test
  void workerSettingsClampAndDefault() {
    KkGuardProperties.Worker worker = new KkGuardProperties().getWorker();
    assertTrue(worker.isEnabled());
    worker.setEnabled(false);
    assertFalse(worker.isEnabled());

    worker.setBatchSize(0);
    assertEquals(1, worker.getBatchSize());
    worker.setBatchSize(8);
    assertEquals(8, worker.getBatchSize());

    worker.setLeaseDuration(null);
    assertEquals(Duration.ofMinutes(2), worker.getLeaseDuration());
    worker.setLeaseDuration(Duration.ofSeconds(30));
    assertEquals(Duration.ofSeconds(30), worker.getLeaseDuration());

    worker.setIdleDelay(null);
    assertEquals(Duration.ofSeconds(5), worker.getIdleDelay());
    worker.setIdleDelay(Duration.ofSeconds(1));
    assertEquals(Duration.ofSeconds(1), worker.getIdleDelay());
  }
}
