package com.github.klboke.kkrepo.persistence.jdbc.api;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class PersistenceApiContractsTest {
  @Test
  void sanitizesNullAuditQueryToTheDefaultPage() {
    SecurityAuditDao.AuditLogQuery sanitized = SecurityAuditDao.AuditLogQuery.sanitize(null);

    assertAll(
        () -> assertEquals(0, sanitized.page()),
        () -> assertEquals(50, sanitized.size()),
        () -> assertNull(sanitized.query()),
        () -> assertNull(sanitized.method()),
        () -> assertNull(sanitized.outcome()));
  }

  @Test
  void sanitizesAuditFiltersAndBoundsPagination() {
    LocalDateTime from = LocalDateTime.of(2026, 7, 1, 8, 30);
    LocalDateTime to = from.plusHours(2);
    SecurityAuditDao.AuditLogQuery sanitized = SecurityAuditDao.AuditLogQuery.sanitize(
        new SecurityAuditDao.AuditLogQuery(
            " package ", "  ", null, " 127.0.0.1 ", " get ", " /repository/releases ",
            " repository:read ", 200, " success ", from, to, -3, 500));

    assertAll(
        () -> assertEquals("package", sanitized.query()),
        () -> assertNull(sanitized.actorSource()),
        () -> assertNull(sanitized.actorUserId()),
        () -> assertEquals("127.0.0.1", sanitized.remoteAddr()),
        () -> assertEquals("GET", sanitized.method()),
        () -> assertEquals("/repository/releases", sanitized.path()),
        () -> assertEquals("repository:read", sanitized.permission()),
        () -> assertEquals(200, sanitized.status()),
        () -> assertEquals("SUCCESS", sanitized.outcome()),
        () -> assertSame(from, sanitized.from()),
        () -> assertSame(to, sanitized.to()),
        () -> assertEquals(0, sanitized.page()),
        () -> assertEquals(200, sanitized.size()));
  }

  @Test
  void appliesTheDefaultAuditPageSizeWhenTheRequestedSizeIsNotPositive() {
    SecurityAuditDao.AuditLogQuery sanitized = SecurityAuditDao.AuditLogQuery.sanitize(
        new SecurityAuditDao.AuditLogQuery(
            null, null, null, null, null, null, null, null, null, null, null, 2, 0));

    assertEquals(2, sanitized.page());
    assertEquals(50, sanitized.size());
  }

  @Test
  void normalizesSupportedUiLanguagesAtThePublicBoundary() {
    assertAll(
        () -> assertEquals("en", UiSettingsDao.normalizeDefaultLanguage(null)),
        () -> assertEquals("en", UiSettingsDao.normalizeDefaultLanguage("  ")),
        () -> assertEquals("browser", UiSettingsDao.normalizeDefaultLanguage(" BROWSER ")),
        () -> assertEquals("zh-CN", UiSettingsDao.normalizeDefaultLanguage("zh")),
        () -> assertEquals("zh-CN", UiSettingsDao.normalizeDefaultLanguage("ZH-CN")),
        () -> assertEquals("zh-CN", UiSettingsDao.normalizeDefaultLanguage("zh_CN")),
        () -> assertEquals("en", UiSettingsDao.normalizeDefaultLanguage("en-US")),
        () -> assertEquals("en", UiSettingsDao.normalizeDefaultLanguage("EN")));
  }

  @Test
  void rejectsUnsupportedUiLanguagesAtThePublicBoundary() {
    IllegalArgumentException thrown = assertThrows(
        IllegalArgumentException.class,
        () -> UiSettingsDao.normalizeDefaultLanguage("xx"));

    assertEquals("Unsupported UI default language: xx", thrown.getMessage());
  }

  @Test
  void normalizesEveryUiLanguageAndItsVariants() {
    for (String language : UiSettingsDao.LANGUAGES) {
      assertEquals(language, UiSettingsDao.normalizeDefaultLanguage(language));
      assertEquals(language, UiSettingsDao.normalizeDefaultLanguage(language.toLowerCase()));
      assertEquals(language, UiSettingsDao.normalizeDefaultLanguage(language.replace('-', '_')));
    }
    assertEquals("pt-BR", UiSettingsDao.normalizeDefaultLanguage("pt"));
    assertEquals("fr", UiSettingsDao.normalizeDefaultLanguage(" FR "));
  }

  @Test
  void normalizesUiThemeIdentifiersAtThePublicBoundary() {
    assertAll(
        () -> assertEquals("default", UiSettingsDao.normalizeDefaultTheme(null)),
        () -> assertEquals("default", UiSettingsDao.normalizeDefaultTheme("  ")),
        () -> assertEquals("midnight-blue", UiSettingsDao.normalizeDefaultTheme(" Midnight-Blue ")));
  }

  @Test
  void browseChildIsALeafOnlyWhenItOwnsAnAssetAndHasNoChildren() {
    BrowseNodeDao.BrowseChild leaf = browseChild(10L, false);
    BrowseNodeDao.BrowseChild directoryWithAsset = browseChild(10L, true);
    BrowseNodeDao.BrowseChild emptyDirectory = browseChild(null, false);

    assertTrue(leaf.leaf());
    assertFalse(directoryWithAsset.leaf());
    assertFalse(emptyDirectory.leaf());
  }

  @Test
  void missingDockerManifestCarriesNoPersistentIdentifiers() {
    DockerRegistryDao.DeletedManifest missing = DockerRegistryDao.DeletedManifest.notFound();

    assertEquals(0, missing.deleted());
    assertNull(missing.assetId());
    assertNull(missing.assetBlobId());
  }

  @Test
  void conanRepositoryRevisionBatchIsDistinctNullSafeAndUsesPointLookups() {
    ArrayList<Long> lookups = new ArrayList<>();
    ConanRegistryDao conan = (ConanRegistryDao) Proxy.newProxyInstance(
        ConanRegistryDao.class.getClassLoader(),
        new Class<?>[] {ConanRegistryDao.class},
        (proxy, method, arguments) -> {
          if (method.isDefault()) {
            return InvocationHandler.invokeDefault(proxy, method, arguments);
          }
          if (method.getName().equals("currentRepositoryRevision")) {
            long repositoryId = (long) arguments[0];
            lookups.add(repositoryId);
            return repositoryId * 11;
          }
          throw new UnsupportedOperationException(method.getName());
        });

    assertEquals(Map.of(), conan.currentRepositoryRevisions(null));
    assertEquals(
        Map.of(1L, 11L, 2L, 22L),
        conan.currentRepositoryRevisions(List.of(1L, 2L, 1L)));
    assertEquals(List.of(1L, 2L), lookups);
  }

  @Test
  void defaultCleanupLookupsRespectFamilyAndRepositoryBoundaries() {
    var nativeRow = cleanupComponent(1L, 10L, "go-module");
    var migrated = cleanupComponent(2L, 10L, "package");
    var foreign = cleanupComponent(3L, 20L, "go-module");
    var byId = Map.of(1L, nativeRow, 2L, migrated, 3L, foreign);
    var reads = new ArrayList<String>();
    ComponentDao components = (ComponentDao) Proxy.newProxyInstance(ComponentDao.class.getClassLoader(),
        new Class<?>[] {ComponentDao.class}, (proxy, method, arguments) -> {
          return switch (method.getName()) {
            case "listByRepositoryId" -> List.of(migrated, nativeRow);
            case "findById", "findByIdForUpdate" -> {
              reads.add(method.getName());
              yield Optional.ofNullable(byId.get(arguments[0]));
            }
            default -> InvocationHandler.invokeDefault(proxy, method, arguments);
          };
        });
    var family = new ComponentDao.CleanupFamilyCursor("", "example.com/demo", "go-module");
    assertEquals(List.of(nativeRow), components.listCleanupFamilyPage(10, family, false, 0, 2));
    assertEquals(List.of(nativeRow), components.listCleanupFamilyPage(10, family, true, 0, 1));
    assertEquals(List.of(migrated), components.listCleanupFamilyPage(10, family, true, 1, 1));
    for (boolean lock : List.of(false, true)) {
      reads.clear();
      assertEquals(List.of(ComponentDao.CleanupWitness.from(nativeRow)), components.findCleanupWitnesses(10, List.of(1L, 3L, 4L), lock));
      assertEquals(java.util.Collections.nCopies(3, lock ? "findByIdForUpdate" : "findById"), reads);
    }
  }

  private static ComponentRecord cleanupComponent(long id, long repositoryId, String kind) {
    return new ComponentRecord(id, repositoryId, RepositoryFormat.GO, null, "example.com/demo",
        "v1.0." + id, kind, new byte[32], Map.of(), Instant.EPOCH);
  }

  @Test
  void componentSearchPageDefaultAppliesTheReferenceFilterInIdOrder() {
    ComponentRecord tool = searchComponent(3, RepositoryFormat.MAVEN2, "tool", Map.of("packaging", "jar", "size", 4));
    ComponentRecord toolbox = searchComponent(2, RepositoryFormat.MAVEN2, "toolbox", Map.of());
    ComponentRecord npm = searchComponent(4, RepositoryFormat.NPM, "tool", Map.of());
    ComponentDao components = (ComponentDao) Proxy.newProxyInstance(ComponentDao.class.getClassLoader(),
        new Class<?>[] {ComponentDao.class}, (proxy, method, arguments) ->
            method.getName().equals("listByRepositoryId")
                ? List.of(npm, tool, toolbox) : InvocationHandler.invokeDefault(proxy, method, arguments));

    assertEquals(List.of(toolbox, tool), components.listSearchPage(
        1, RepositoryFormat.MAVEN2, ComponentSearchFilter.NONE, 0, 10, 1).components());
    assertEquals(List.of(toolbox), components.listSearchPage(
        1, RepositoryFormat.MAVEN2, ComponentSearchFilter.NONE, 0, 1, 1).components());
    assertEquals(List.of(tool), components.listSearchPage(
        1, RepositoryFormat.MAVEN2, ComponentSearchFilter.NONE, 2, 10, 1).components());
    assertEquals(List.of(tool), components.listSearchPage(
        1, RepositoryFormat.MAVEN2, keyword("tool"), 0, 10, 1).components());
    assertEquals(List.of(toolbox, tool), components.listSearchPage(
        1, RepositoryFormat.MAVEN2, keyword("tool*"), 0, 10, 1).components());
    assertEquals(List.of(tool), components.listSearchPage(
        1, RepositoryFormat.MAVEN2, keyword("packaging-jar"), 0, 10, 1).components());
    assertEquals(List.of(), components.listSearchPage(
        1, RepositoryFormat.MAVEN2, keyword("-*"), 0, 10, 1).components());
    // A full page may have more components after it; the default examines no document on its own.
    assertEquals(new ComponentDao.SearchPage(List.of(toolbox), 2L, 0), components.listSearchPage(
        1, RepositoryFormat.MAVEN2, keyword("tool*"), 0, 1, 1));
    assertEquals(new ComponentDao.SearchPage(List.of(tool), null, 0), components.listSearchPage(
        1, RepositoryFormat.MAVEN2, keyword("tool*"), 2, 2, 1));
  }

  private static ComponentSearchFilter keyword(String value) {
    return new ComponentSearchFilter(null, null, null, new ComponentSearchFilter.KeywordCriterion(value));
  }

  private static ComponentRecord searchComponent(
      long id, RepositoryFormat format, String name, Map<String, Object> attributes) {
    return new ComponentRecord(id, 1L, format, "com.acme", name, "1.0", null, null, attributes, null);
  }

  @Test
  void assetPageDefaultSkipsTheAssetsAlreadyReadInTheFirstComponentOnly() {
    Map<Long, List<AssetRecord>> stored = Map.of(
        4L, List.of(searchAsset(9, 4), searchAsset(5, 4), searchAsset(7, 4)),
        8L, List.of(searchAsset(6, 8), searchAsset(2, 8)));
    AssetDao assets = (AssetDao) Proxy.newProxyInstance(AssetDao.class.getClassLoader(),
        new Class<?>[] {AssetDao.class}, (proxy, method, arguments) ->
            method.getName().equals("listAssetsByComponent")
                ? stored.get(arguments[0]) : InvocationHandler.invokeDefault(proxy, method, arguments));

    assertEquals(List.of(7L, 9L, 2L), assets.listAssetPageByComponents(List.of(8L, 4L), 5, 3).stream()
        .map(AssetRecord::id).toList());
    assertEquals(List.of(), assets.listAssetPageByComponents(List.of(), 0, 3));
  }

  private static AssetRecord searchAsset(long id, long componentId) {
    String path = "com/acme/" + id + ".jar";
    return new AssetRecord(id, 1L, componentId, null, RepositoryFormat.MAVEN2, path, null, path,
        null, null, null, null, null, Map.of());
  }

  @Test
  void componentSearchDefaultDelegatesTheFirstPageAndRejectsACursor() {
    ComponentDao.ComponentSearchRow row = new ComponentDao.ComponentSearchRow(
        7L,
        11L,
        "releases",
        RepositoryFormat.MAVEN2,
        "com.acme",
        "library",
        "1.0.0",
        "component",
        Instant.EPOCH,
        null);
    ComponentDao components = (ComponentDao) Proxy.newProxyInstance(
        ComponentDao.class.getClassLoader(),
        new Class<?>[] {ComponentDao.class},
        (proxy, method, arguments) -> {
          if (method.isDefault()) {
            return InvocationHandler.invokeDefault(proxy, method, arguments);
          }
          if (method.getName().equals("searchByRepositoryIds")
              && method.getParameterCount() == 4) {
            assertEquals(List.of(11L), arguments[0]);
            assertEquals(RepositoryFormat.MAVEN2, arguments[1]);
            assertEquals("library", arguments[2]);
            assertEquals(25, arguments[3]);
            return List.of(row);
          }
          throw new UnsupportedOperationException(method.getName());
        });

    assertEquals(
        List.of(row),
        components.searchPageByRepositoryIds(
            List.of(11L), RepositoryFormat.MAVEN2, "library", null, 25));
    assertThrows(
        UnsupportedOperationException.class,
        () -> components.searchPageByRepositoryIds(
            List.of(11L),
            RepositoryFormat.MAVEN2,
            "library",
            ComponentDao.ComponentSearchCursor.after(row),
            25));
  }

  private static BrowseNodeDao.BrowseChild browseChild(Long assetId, boolean hasChildren) {
    return new BrowseNodeDao.BrowseChild(
        1L,
        "org/example",
        "example",
        2,
        assetId,
        null,
        assetId == null ? null : 42L,
        assetId == null ? null : "application/octet-stream",
        null,
        Instant.parse("2026-07-01T00:00:00Z"),
        hasChildren,
        assetId != null);
  }
}
