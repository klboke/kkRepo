package com.github.klboke.kkrepo.migration.nexus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import groovy.lang.GroovyShell;
import groovy.lang.Script;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

public class RepositoryDataExportScriptTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String URL = "jdbc:h2:mem:repositoryDataExport";
  private static final int PAGE_SIZE = 10;

  @Test
  void firstAndResumedPagesReadOnlyOnePageInRepositoryPathOrder() throws Exception {
    var field = NexusRestClient.class.getDeclaredField("LOCAL_REPOSITORY_DATA_EXPORT_SCRIPT");
    field.setAccessible(true);
    Script script = new GroovyShell().parse((String) field.get(null));
    script.setProperty("container", new Container());

    try (Connection db = DriverManager.getConnection(URL); var statement = db.createStatement()) {
      // Nexus has both a repository FK index and a unique (repository_id, path) index.
      statement.execute("""
          create table repository(id int primary key, name varchar);
          insert into repository values (42, 'Snapshots');
          create table maven2_content_repository(repository_id int primary key, config_repository_id int);
          insert into maven2_content_repository values (1, 42), (2, 43);
          create table maven2_asset(
            asset_id int primary key, repository_id int references maven2_content_repository,
            path varchar not null, kind varchar, asset_blob_id int, component_id int,
            last_downloaded timestamp, attributes varchar, created timestamp, last_updated timestamp,
            unique(repository_id, path));
          create index asset_path on maven2_asset(path);
          create table maven2_asset_blob(
            asset_blob_id int primary key, blob_ref varchar, blob_size bigint, content_type varchar,
            checksums varchar, blob_created timestamp, created_by varchar, created_by_ip varchar,
            added_to_repository timestamp);
          create table maven2_component(
            component_id int primary key, namespace varchar, name varchar, kind varchar,
            version varchar, attributes varchar, created timestamp, last_updated timestamp);
          insert into maven2_asset(asset_id, repository_id, path)
            select 1001-x, 1, '/pkg/' || lpad(x, 4, '0') from system_range(1, 1000);
          insert into maven2_asset(asset_id, repository_id, path) values (1001, 2, '/pkg/0001');
          analyze;
          """);

      JsonNode first = page(script, db, "");
      assertEquals(PAGE_SIZE, first.get("assets").size());
      assertEquals("pkg/0001", first.at("/assets/0/path").asText());
      assertEquals("pkg/0010", first.get("nextAfterPath").asText());
      assertFalse(first.get("complete").asBoolean());

      JsonNode next = page(script, db, first.get("nextAfterPath").asText());
      assertEquals(PAGE_SIZE, next.get("assets").size());
      assertEquals("pkg/0011", next.at("/assets/0/path").asText());
      assertEquals("pkg/0020", next.get("nextAfterPath").asText());
      assertFalse(next.get("complete").asBoolean());

      JsonNode last = page(script, db, "pkg/0999");
      assertEquals(1, last.get("assets").size());
      assertEquals("pkg/1000", last.get("nextAfterPath").asText());
      assertTrue(last.get("complete").asBoolean());

      statement.execute("""
          update maven2_asset set last_updated = timestamp '2026-05-01 00:00:00';
          insert into maven2_asset_blob(asset_blob_id, added_to_repository, blob_created) values
            (1, timestamp with time zone '2026-06-01 00:00:00+00', null), (2, null, timestamp '2026-06-02 00:00:00'),
            (3, null, timestamp '2026-01-01 00:00:00');
          update maven2_asset set asset_blob_id = 1 where path = '/pkg/0041';
          update maven2_asset set asset_blob_id = 2 where path = '/pkg/0061';
          update maven2_asset set last_updated = timestamp '2026-06-03 00:00:00' where path >= '/pkg/0079';
          update maven2_asset set asset_blob_id = 3 where path = '/pkg/0079';
          """);
      var empty = incremental(script, "");
      assertEquals(0, empty.get("assets").size());
      assertEquals("pkg/0040", empty.get("nextAfterPath").asText());
      assertFalse(empty.get("complete").asBoolean());
      var sparse = incremental(script, "pkg/0040");
      assertEquals(3, sparse.get("assets").size());
      assertEquals("pkg/0041", sparse.at("/assets/0/path").asText());
      assertEquals("pkg/0061", sparse.at("/assets/1/path").asText());
      assertEquals("pkg/0080", sparse.at("/assets/2/path").asText());
      assertEquals("pkg/0080", sparse.get("nextAfterPath").asText());
      var dense = incremental(script, "pkg/0080");
      assertEquals(PAGE_SIZE, dense.get("assets").size());
      assertEquals("pkg/0090", dense.get("nextAfterPath").asText());
      var tail = incremental(script, "pkg/0998");
      assertEquals(2, tail.get("assets").size());
      assertTrue(tail.get("complete").asBoolean());
      assertTrue(incremental(script, "pkg/1000").get("complete").asBoolean());
    }
  }

  private static JsonNode incremental(Script script, String cursor) throws Exception {
    script.setProperty("args", JSON.writeValueAsString(Map.of(
        "repositoryName", "Snapshots", "repositoryFormat", "maven2",
        "metadataEngine", "DATASTORE_H2", "afterPath", cursor, "pageSize", PAGE_SIZE,
        "since", "2026-06-01T00:00:00Z")));
    return JSON.readTree((String) script.run());
  }

  private static JsonNode page(Script script, Connection db, String cursor) throws Exception {
    script.setProperty("args", JSON.writeValueAsString(Map.of(
        "repositoryName", "Snapshots", "repositoryFormat", "maven2",
        "metadataEngine", "DATASTORE_H2", "afterPath", cursor, "pageSize", PAGE_SIZE)));
    try (var statement = db.createStatement()) {
      statement.execute("set query_statistics false");
      statement.execute("set query_statistics true");
      JsonNode result = JSON.readTree((String) script.run());
      // Capture the SQL executed by this page, including the script's choice of path predicate.
      try (var queries = statement.executeQuery("""
          select sql_statement from information_schema.query_statistics
          where lower(sql_statement) like '%maven2_asset_blob%'
          """)) {
        assertTrue(queries.next());
        assertBoundedScan(db, queries.getString(1), cursor);
        assertFalse(queries.next());
      }
      return result;
    }
  }

  private static void assertBoundedScan(Connection db, String sql, String cursor) throws SQLException {
    try (var explain = db.prepareStatement("explain analyze " + sql)) {
      explain.setInt(1, 1);
      if (explain.getParameterMetaData().getParameterCount() == 2) {
        explain.setString(2, cursor.isEmpty() ? "" : "/" + cursor);
      }
      try (var rows = explain.executeQuery()) {
        assertTrue(rows.next());
        String plan = rows.getString(1);
        // The first scan is the asset table. H2 may also visit the exclusive lower bound once.
        var scan = Pattern.compile("scanCount: (\\d+)").matcher(plan);
        assertTrue(scan.find(), plan);
        assertTrue(Integer.parseInt(scan.group(1)) <= PAGE_SIZE + 1, plan);
      }
    }
  }

  public static class Container {
    public Container lookup(String role) {
      return this;
    }

    public Optional<Container> get(String name) {
      return Optional.of(this);
    }

    public Connection openConnection() throws SQLException {
      return DriverManager.getConnection(URL);
    }
  }
}
