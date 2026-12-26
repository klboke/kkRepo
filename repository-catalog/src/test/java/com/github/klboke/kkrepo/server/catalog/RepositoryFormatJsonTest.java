package com.github.klboke.kkrepo.server.catalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.GroupSettings;
import java.util.List;
import org.junit.jupiter.api.Test;

class RepositoryFormatJsonTest {
  private final ObjectMapper mapper = new ObjectMapper();

  @Test
  void legacyGroupPayloadsStayReadOnlyUntilAWriterIsSelected() throws Exception {
    var readOnly = new GroupSettings(List.of("hosted"));
    assertEquals(readOnly, mapper.readValue("""
        {"memberNames":["hosted"]}
        """, GroupSettings.class));
    assertEquals(readOnly, new GroupSettings(List.of("hosted"), "  "));
    var writable = mapper.readValue("""
        {"memberNames":["hosted"],"writableMember":" hosted "}
        """, GroupSettings.class);
    assertEquals("hosted", writable.writableMember());
    assertEquals(writable, mapper.readValue(mapper.writeValueAsBytes(writable), GroupSettings.class));
  }

  @Test
  void repositoryFormatUsesNexusWireIds() throws Exception {
    assertEquals("\"maven2\"", mapper.writeValueAsString(RepositoryFormat.MAVEN2));
    assertEquals("\"npm\"", mapper.writeValueAsString(RepositoryFormat.NPM));
    assertEquals("\"nuget\"", mapper.writeValueAsString(RepositoryFormat.NUGET));
    assertEquals("\"rubygems\"", mapper.writeValueAsString(RepositoryFormat.RUBYGEMS));
    assertEquals("\"yum\"", mapper.writeValueAsString(RepositoryFormat.YUM));
    assertEquals("\"pub\"", mapper.writeValueAsString(RepositoryFormat.PUB));
    assertEquals("\"composer\"", mapper.writeValueAsString(RepositoryFormat.COMPOSER));
    assertEquals("\"openvsx\"", mapper.writeValueAsString(RepositoryFormat.OPENVSX));
    assertEquals(RepositoryFormat.MAVEN2, mapper.readValue("\"maven2\"", RepositoryFormat.class));
    assertEquals(RepositoryFormat.NPM, mapper.readValue("\"npm\"", RepositoryFormat.class));
    assertEquals(RepositoryFormat.NUGET, mapper.readValue("\"nuget\"", RepositoryFormat.class));
    assertEquals(RepositoryFormat.RUBYGEMS, mapper.readValue("\"rubygems\"", RepositoryFormat.class));
    assertEquals(RepositoryFormat.YUM, mapper.readValue("\"yum\"", RepositoryFormat.class));
    assertEquals(RepositoryFormat.PUB, mapper.readValue("\"pub\"", RepositoryFormat.class));
    assertEquals(RepositoryFormat.COMPOSER, mapper.readValue("\"composer\"", RepositoryFormat.class));
    assertEquals(RepositoryFormat.OPENVSX, mapper.readValue("\"openvsx\"", RepositoryFormat.class));
  }

  @Test
  void repositoryFormatDoesNotAcceptLegacyMavenAlias() {
    assertThrows(
        JsonProcessingException.class,
        () -> mapper.readValue("\"maven\"", RepositoryFormat.class));
  }
}
