package com.github.klboke.kkrepo.server.config;

import static com.github.klboke.kkrepo.server.config.BrowseDirectoryDeletionSmokeChecks.request;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BrowseNodeDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPathParser;
import com.github.klboke.kkrepo.protocol.npm.NpmPackageId;
import com.github.klboke.kkrepo.protocol.npm.NpmPathParser;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.cache.GroupCacheReconciler;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.CreateCommand;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.GroupSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.ProxySettings;
import com.github.klboke.kkrepo.server.maven.MavenAssetWriter;
import com.github.klboke.kkrepo.server.npm.NpmAssetWriter;
import com.github.klboke.kkrepo.server.npm.NpmGroupService;
import com.github.klboke.kkrepo.server.npm.NpmPackumentVariant;
import com.github.klboke.kkrepo.server.repositories.RepositoryService;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Browse deletion and upgrade repair against two replicas sharing the same database and store. */
final class GroupCacheReclamationSmokeChecks {
  private static final String JAR = "org/demo/cache/1.0/cache-1.0.jar";
  private static final String PACKAGE = "cache-demo";

  static void exercise(ConfigurableApplicationContext first, ConfigurableApplicationContext second)
      throws Exception {
    HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var gone = new AtomicBoolean();
    upstream.createContext("/", exchange -> {
      boolean jar = exchange.getRequestURI().getPath().endsWith(JAR);
      byte[] body = (jar ? "member jar bytes" : """
          {"name":"cache-demo","dist-tags":{"latest":"1.0.0"},"versions":{
            "1.0.0":{"name":"cache-demo","version":"1.0.0",
            "dist":{"tarball":"https://registry.npmjs.org/cache-demo/-/cache-demo-1.0.0.tgz"}}}}
          """).getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Content-Type", jar ? "application/java-archive" : "application/json");
      exchange.sendResponseHeaders(gone.get() ? 404 : 200, body.length);
      try (var stream = exchange.getResponseBody()) { stream.write(body); }
    });
    upstream.start();
    try {
      var repositories = first.getBean(RepositoryService.class);
      var registry = first.getBean(RepositoryRuntimeRegistry.class);
      for (var format : List.of("maven2", "npm")) {
        String remote = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/" + format + "/";
        var proxy = repositories.create(new CreateCommand("cache-" + format + "-proxy", format + "-proxy",
            true, "smoke-file", true, null, new ProxySettings(remote, 1440, 1440, true), null, null, null, null));
        for (String prefix : List.of("cache-", "legacy-")) {
          String name = prefix + format;
          repositories.create(new CreateCommand(name, format + "-group", true, "smoke-file", true,
              null, null, null, null, null, new GroupSettings(List.of(proxy.name()))));
          if (format.equals("maven2")) {
            assertEquals(200, request(first, "GET", "/repository/" + name + "/" + JAR, null, true).statusCode());
          } else {
            var group = registry.resolve(name).orElseThrow();
            for (var variant : NpmPackumentVariant.values()) {
              var response = first.getBean(NpmGroupService.class).get(group, new NpmPathParser().parse(PACKAGE),
                  "http://localhost/repository/" + name, false, variant);
              try (var body = response.body()) { assertTrue(body.readAllBytes().length > 0); }
            }
          }
        }
      }
      gone.set(true);
      checkDeletion(first, second);
    } finally {
      upstream.stop(0);
    }
  }

  private static void checkDeletion(ConfigurableApplicationContext first, ConfigurableApplicationContext second)
      throws Exception {
    var repositories = first.getBean(RepositoryDao.class);
    var registry = second.getBean(RepositoryRuntimeRegistry.class);
    var assets = second.getBean(AssetDao.class);
    var tx = new TransactionTemplate(second.getBean(PlatformTransactionManager.class));
    var maven = registry.resolve("cache-maven2").orElseThrow();
    var npmGroup = registry.resolve("cache-npm").orElseThrow();
    long npm = npmGroup.id();
    var root = assets.findAssetByPath(npmGroup.members().getFirst().id(), PACKAGE).orElseThrow();
    long oldMaven = registry.resolve("legacy-maven2").orElseThrow().id();
    long oldNpm = registry.resolve("legacy-npm").orElseThrow().id();
    var source = assets.findAssetByPath(maven.members().getFirst().id(), JAR).orElseThrow();
    var snapshot = CachedAssetMetadata.of(source, assets.findBlobById(source.assetBlobId()).orElseThrow());
    var variants = List.of(PACKAGE, NpmPackumentVariant.INSTALL_V1.cachePath(NpmPackageId.parse(PACKAGE)));
    var npmBlob = assets.findAssetByPath(npm, PACKAGE).orElseThrow().assetBlobId();
    // A complete scan must preserve all valid references and both variants.
    reconcile(first, second);
    assertEquals(source.assetBlobId(), assets.findAssetByPath(maven.id(), JAR).orElseThrow().assetBlobId());
    for (var path : variants) assertTrue(assets.findAssetByPath(npm, path).isPresent());

    // Simulate stale groups that no longer receive member events, as on an upgraded installation.
    repositories.clearMembers(oldMaven);
    repositories.clearMembers(oldNpm);
    tx.executeWithoutResult(status -> {
      assets.deleteAssetById(source.id());
      status.setRollbackOnly();
    });
    assertTrue(assets.findAssetByPath(maven.id(), JAR).isPresent());
    for (String target : List.of("cache-maven2?path=" + JAR, "cache-npm-proxy?path=" + PACKAGE)) {
      var response = request(first, "DELETE", "/internal/browse/" + target, null, true);
      assertEquals(200, response.statusCode(), response.body());
    }
    assertTrue(assets.findAssetById(source.id()).isEmpty());
    assertTrue(assets.findAssetByPath(maven.id(), JAR).isEmpty());
    assertTrue(second.getBean(BrowseNodeDao.class).findNode(maven.id(), JAR).isEmpty());
    for (var path : variants) assertTrue(assets.findAssetByPath(npm, path).isEmpty());
    assertTrue(assets.findAssetByPath(oldMaven, JAR).isPresent());
    for (var path : variants) assertTrue(assets.findAssetByPath(oldNpm, path).isPresent());
    // A late promotion from a replica's pre-delete snapshot must not recreate the group row.
    assertNull(second.getBean(MavenAssetWriter.class).referenceCachedAsset(maven,
        new MavenPathParser().parsePath(JAR), snapshot, "group", "cache-maven2-proxy"));
    var storage = second.getBean(BlobStorageRegistry.class).forBlobStoreId(npmGroup.blobStoreId());
    assertNull(second.getBean(NpmAssetWriter.class).writePackageRootCache(
        npmGroup, storage, npmGroup.blobStoreId(), NpmPackageId.parse(PACKAGE),
        NpmPackumentVariant.FULL, "{}".getBytes(StandardCharsets.UTF_8), "group", npmGroup.name(),
        Map.of(), Map.of(), true, Map.of(root.id(), root.assetBlobId())));
    assertTrue(assets.findAssetByPath(npm, PACKAGE).isEmpty());
    assertEquals(404, request(second, "GET", "/repository/cache-maven2/" + JAR, null, true).statusCode());
    assertEquals(404, request(second, "GET", "/repository/cache-npm/" + PACKAGE, null, true).statusCode());
    tx.executeWithoutResult(status -> assertTrue(assets.lockLiveBlobById(source.assetBlobId()).isPresent()));

    // Restore the old membership graph with dangling cache references. No client reads these paths.
    repositories.replaceMembers(oldMaven, List.of(source.repositoryId()));
    repositories.replaceMembers(oldNpm, List.of(root.repositoryId()));
    reconcile(first, second);
    assertTrue(assets.findAssetByPath(oldMaven, JAR).isEmpty());
    for (var path : variants) assertTrue(assets.findAssetByPath(oldNpm, path).isEmpty());
    tx.executeWithoutResult(status -> {
      assertTrue(assets.lockDeletedBlobById(source.assetBlobId()).isPresent());
      assertTrue(assets.lockDeletedBlobById(npmBlob).isPresent());
    });
  }

  private static void reconcile(ConfigurableApplicationContext first, ConfigurableApplicationContext second) {
    int pages = first.getBean(RepositoryDao.class).list().size();
    for (int i = 0; i < pages; i++) {
      (i % 2 == 0 ? first : second).getBean(GroupCacheReconciler.class).reconcilePage();
    }
  }
}
