package com.github.klboke.kkrepo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import org.junit.jupiter.api.Test;

class RepositoryAttributesTest {
  @Test
  void onlyAnExplicitWritableMemberEnablesDockerPush() {
    assertNull(RepositoryAttributes.dockerWritableMember(null));
    assertNull(RepositoryAttributes.dockerWritableMember(Map.of("group", Map.of("writableMember", true))));
    assertNull(RepositoryAttributes.dockerWritableMember(Map.of("group", Map.of("writableMember", " "))));
    assertEquals("hosted", RepositoryAttributes.dockerWritableMember(Map.of("group", Map.of("writableMember", "hosted"))));
  }

  @Test
  void explicitYumDepthTakesPrecedenceOverEitherMigratedRepresentation() {
    var yum = Map.of("repodataDepth", "2");
    var source = Map.of("yum", yum);
    assertEquals(0, RepositoryAttributes.yumRepodataDepth(null));
    assertEquals(2, RepositoryAttributes.yumRepodataDepth(Map.of("sourceRepository", source)));
    assertEquals(2, RepositoryAttributes.yumRepodataDepth(Map.of("sourceRepository", Map.of("attributes", source))));
    assertEquals(0, RepositoryAttributes.yumRepodataDepth(
        Map.of("yum", Map.of("repodataDepth", 0), "sourceRepository", source)));
    assertThrows(IllegalArgumentException.class,
        () -> RepositoryAttributes.yumRepodataDepth(Map.of("yum", Map.of("repodataDepth", -1))));
  }

  @Test
  void conanDefaultsStayUnsetAndOverridesAcceptNumericAndStringValues() {
    assertEquals(new RepositoryAttributes.ConanOverrides(null, null), RepositoryAttributes.conanOverrides(Map.of()));
    assertEquals(new RepositoryAttributes.ConanOverrides(20, null),
        RepositoryAttributes.conanOverrides(Map.of("conan", Map.of("manifestMaxEntries", "20"))));
    assertEquals(new RepositoryAttributes.ConanOverrides(null, 1024),
        RepositoryAttributes.conanOverrides(Map.of("conan", Map.of("manifestMaxBytes", 1024))));
  }
}
