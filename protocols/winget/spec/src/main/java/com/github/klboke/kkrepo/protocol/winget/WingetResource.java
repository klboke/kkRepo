package com.github.klboke.kkrepo.protocol.winget;

import static com.github.klboke.kkrepo.protocol.winget.WingetProtocol.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.UUID;

/** Official whole-manifest and nested management resources share the same stored document. */
public record WingetResource(Kind kind, String id, String version, String item, boolean collection) {
  public enum Kind {
    MANIFEST("PackageIdentifier"), PACKAGE("PackageIdentifier"), VERSION("PackageVersion"),
    LOCALE("PackageLocale"), INSTALLER("InstallerIdentifier");

    final String field;
    Kind(String field) { this.field = field; }
  }

  public static WingetResource parse(String path) {
    String[] parts = path.split("/", -1);
    for (String part : parts) if (part.isBlank()) throw missing();
    if (parts[0].equals("packageManifests") && parts.length <= 2) return root(Kind.MANIFEST, parts);
    if (!parts[0].equals("packages")) throw missing();
    if (parts.length <= 2) return root(Kind.PACKAGE, parts);
    if (!parts[2].equals("versions") || parts.length > 6) throw missing();
    String id = WingetManifest.identifier(parts[1]);
    String version = parts.length > 3 ? WingetManifest.version(parts[3]) : null;
    if (parts.length <= 4) return new WingetResource(Kind.VERSION, id, version, version, version == null);
    Kind kind = switch (parts[4]) {
      case "locales" -> Kind.LOCALE;
      case "installers" -> Kind.INSTALLER;
      default -> throw missing();
    };
    return new WingetResource(kind, id, version, parts.length > 5 ? parts[5] : null, parts.length == 5);
  }

  private static WingetResource root(Kind kind, String[] parts) {
    String id = parts.length == 2 ? WingetManifest.identifier(parts[1]) : null;
    return new WingetResource(kind, id, null, id, id == null);
  }

  public String allowed(boolean hosted) {
    if (!hosted) return kind == Kind.MANIFEST && !collection ? "GET" : "";
    if (collection) return kind == Kind.MANIFEST ? "POST" : "GET, POST";
    return "GET, PUT, DELETE";
  }

  public String target(ObjectNode input) {
    if (input == null) return id;
    if (kind == Kind.INSTALLER && collection && !input.hasNonNull(kind.field)) {
      input.put(kind.field, UUID.randomUUID().toString());
    }
    String value = text(input, kind.field, 128);
    if (!collection) require(item.equals(value), kind.field + " does not match path");
    if (kind == Kind.PACKAGE) only(input, kind.field);
    if (kind == Kind.VERSION) only(input, kind.field, "DefaultLocale", "Channel");
    if (kind == Kind.MANIFEST) WingetManifest.validate(input, false, true);
    return id == null ? WingetManifest.identifier(value) : id;
  }

  private ArrayNode children(ObjectNode document) {
    ArrayNode versions = document.withArray("Versions");
    if (kind == Kind.VERSION) return versions;
    int index = find(versions, "PackageVersion", version);
    if (index < 0 || !version.equals(versions.get(index).path("PackageVersion").asText())) throw missing();
    var parent = (ObjectNode) versions.get(index);
    String field = kind == Kind.LOCALE ? "Locales" : "Installers";
    if (parent.path(field).isNull()) parent.remove(field);
    return parent.withArray(field);
  }

  private static int find(ArrayNode array, String field, String item) {
    for (int i = 0; i < array.size(); i++) {
      if (key(array.get(i).path(field).asText()).equals(key(item))) return i;
    }
    return -1;
  }

  private ObjectNode view(JsonNode entry) {
    if (kind == Kind.PACKAGE) return object().set("PackageIdentifier", entry.get("PackageIdentifier"));
    if (kind == Kind.VERSION) return object().<ObjectNode>setAll((ObjectNode) entry)
        .retain(List.of("PackageVersion", "DefaultLocale", "Channel"));
    return (ObjectNode) entry;
  }

  public JsonNode read(ObjectNode document) {
    if (document == null) throw missing();
    if (kind == Kind.PACKAGE) return view(document);
    ArrayNode array = children(document);
    if (!collection) {
      int index = find(array, kind.field, item);
      if (index < 0 || !item.equals(array.get(index).path(kind.field).asText())) throw missing();
      return view(array.get(index));
    }
    ArrayNode values = array();
    array.forEach(entry -> values.add(view(entry)));
    return values;
  }

  /** A null input denotes DELETE. A null result deletes the package row. */
  public ObjectNode mutate(ObjectNode document, ObjectNode input) {
    if (kind == Kind.PACKAGE || kind == Kind.MANIFEST) {
      checkExistence(document != null);
      if (input == null || kind == Kind.MANIFEST) return input;
      if (document == null) document = object().set("Versions", array());
      document.set(kind.field, input.get(kind.field));
    } else {
      if (document == null) throw missing();
      ArrayNode children = children(document);
      int index = find(children, kind.field, collection ? input.get(kind.field).asText() : item);
      checkExistence(index >= 0);
      if (!collection && !item.equals(children.get(index).path(kind.field).asText())) throw missing();
      if (collection) children.add(input);
      else if (input == null) children.remove(index);
      else if (kind == Kind.VERSION) {
        ObjectNode old = (ObjectNode) children.get(index);
        old.remove("Channel");
        old.setAll(input);
      } else children.set(index, input);
    }
    WingetManifest.validate(document, true, false);
    return document;
  }

  private void checkExistence(boolean exists) {
    if (collection && exists) throw new Failure(409, "Resource already exists");
    if (!collection && !exists) throw missing();
  }

  public static Failure missing() { return new Failure(404, "Resource not found"); }
}
