package com.github.klboke.kkrepo.server.openvsx;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.protocol.openvsx.OpenVsxCoordinates;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.xml.parsers.DocumentBuilderFactory;
import org.springframework.stereotype.Component;

/**
 * Bounded, non-executing VSIX inspector.
 *
 * <p>Only the canonical {@code extension/package.json} (or a single root {@code package.json}) is
 * read. Symlinks, absolute entries, traversal and oversized members are rejected before a
 * publication becomes visible. The optional {@code extension.vsixmanifest} identity supplies the
 * target platform that vsce records outside package.json, and the actual archive member names of
 * the manifest and documentation resources are retained for metadata links.
 */
@Component
final class OpenVsxVsixInspector {
  private static final int MAX_PACKAGE_JSON_BYTES = 4 * 1024 * 1024;
  private static final int MAX_VSIX_MANIFEST_BYTES = 1024 * 1024;
  private static final int MAX_ENTRIES = 100_000;
  private static final long MAX_TOTAL_ENTRY_BYTES = 2L * 1024 * 1024 * 1024;

  private final ObjectMapper objectMapper;

  OpenVsxVsixInspector(ObjectMapper objectMapper) {
    this.objectMapper = objectMapper;
  }

  Inspected inspect(Path file, String submittedFileName) {
    try (ZipInputStream zip = new BoundedZipInputStream(
        Files.newInputStream(file), MAX_TOTAL_ENTRY_BYTES)) {
      Map<String, byte[]> candidates = new LinkedHashMap<>();
      List<String> resourceEntries = new ArrayList<>();
      byte[] vsixManifest = null;
      ZipEntry entry;
      int entries = 0;
      long totalEntryBytes = 0;
      while ((entry = zip.getNextEntry()) != null) {
        if (++entries > MAX_ENTRIES) {
          throw new RepositoryExceptions.BadRequestException("VSIX contains too many entries");
        }
        long declaredSize = entry.getSize();
        if (declaredSize > 0) {
          if (declaredSize > MAX_TOTAL_ENTRY_BYTES - totalEntryBytes) {
            throw new RepositoryExceptions.BadRequestException(
                "VSIX payload is too large to inspect");
          }
          totalEntryBytes += declaredSize;
        }
        String name = entry.getName();
        validateEntryName(name);
        if (entry.isDirectory()) continue;
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("extension/") || lower.equals("extension.vsixmanifest")
            || lower.equals("extension/extension.vsixmanifest")) {
          resourceEntries.add(name);
        }
        if (name.equals("extension/package.json") || name.equals("package.json")) {
          candidates.put(name, readBounded(zip, MAX_PACKAGE_JSON_BYTES));
        } else if (lower.equals("extension.vsixmanifest")
            || lower.equals("extension/extension.vsixmanifest")) {
          if (vsixManifest == null) {
            vsixManifest = readBounded(zip, MAX_VSIX_MANIFEST_BYTES);
          }
        }
      }
      if (candidates.isEmpty()) {
        throw new RepositoryExceptions.BadRequestException(
            "VSIX does not contain extension/package.json");
      }
      String manifestPath = candidates.containsKey("extension/package.json")
          ? "extension/package.json"
          : "package.json";
      byte[] packageJson = candidates.get(manifestPath);
      Map<String, Object> parsed = objectMapper.readValue(
          packageJson, new TypeReference<LinkedHashMap<String, Object>>() {});
      String publisher = string(parsed.get("publisher"));
      String name = string(parsed.get("name"));
      String version = string(parsed.get("version"));
      if (!OpenVsxCoordinates.validName(publisher) || !OpenVsxCoordinates.validName(name)) {
        throw new RepositoryExceptions.BadRequestException(
            "VSIX package.json must declare a valid publisher and name");
      }
      if (!OpenVsxCoordinates.validVersion(version)) {
        throw new RepositoryExceptions.BadRequestException(
            "VSIX package.json must declare a valid version");
      }
      String targetPlatform = firstNonBlank(
          string(parsed.get("targetPlatform")), string(parsed.get("targetPlatformName")));
      org.w3c.dom.Document manifest = parseManifest(vsixManifest);
      if (targetPlatform == null || targetPlatform.isBlank()) {
        targetPlatform = manifestPlatform(manifest);
      }
      if (!OpenVsxCoordinates.validTargetPlatform(targetPlatform)) {
        targetPlatform = null;
      }
      Map<String, String> files = resourceFiles(manifestPath, parsed, resourceEntries);
      // vsce --pre-release records the state in the manifest; "preview" is only a gallery label.
      boolean prerelease = manifestPrerelease(manifest) || version.contains("-");
      String platformSuffix = targetPlatform == null || targetPlatform.isBlank()
          || "universal".equals(targetPlatform) ? "" : "-" + targetPlatform;
      String fileName = submittedFileName == null || submittedFileName.isBlank()
          ? publisher + "." + name + "-" + version + platformSuffix + ".vsix"
          : safeFileName(submittedFileName);
      return new Inspected(publisher, name, version, targetPlatform, prerelease, fileName,
          string(parsed.get("displayName")), string(parsed.get("description")), parsed, files);
    } catch (IOException error) {
      throw new RepositoryExceptions.BadRequestException("Invalid VSIX archive", error);
    }
  }

  private static Map<String, String> resourceFiles(
      String manifestPath, Map<String, Object> packageJson, List<String> entries) {
    Map<String, String> files = new LinkedHashMap<>();
    files.put("manifest", manifestPath);
    String icon = string(packageJson.get("icon"));
    if (icon != null && !icon.isBlank()) {
      String normalized = icon.trim().replace('\\', '/');
      while (normalized.startsWith("./")) normalized = normalized.substring(2);
      while (normalized.startsWith("/")) normalized = normalized.substring(1);
      if (!normalized.startsWith("extension/")) normalized = "extension/" + normalized;
      String actual = matchEntry(entries, normalized);
      if (actual != null) files.put("icon", actual);
    }
    putIfPresent(files, "readme", matchEntry(entries,
        "extension/readme.md", "extension/readme.markdown", "extension/readme.txt",
        "extension/readme"));
    putIfPresent(files, "license", matchEntry(entries,
        "extension/license.txt", "extension/license.md", "extension/license"));
    putIfPresent(files, "changelog", matchEntry(entries,
        "extension/changelog.md", "extension/changelog.txt", "extension/changelog"));
    return files;
  }

  private static void putIfPresent(Map<String, String> files, String key, String value) {
    if (value != null) files.put(key, value);
  }

  private static String matchEntry(List<String> entries, String... candidates) {
    for (String candidate : candidates) {
      for (String entry : entries) {
        if (entry.equalsIgnoreCase(candidate)) return entry;
      }
    }
    return null;
  }

  private static org.w3c.dom.Document parseManifest(byte[] xml) {
    if (xml == null || xml.length == 0) return null;
    try {
      DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
      factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
      factory.setXIncludeAware(false);
      factory.setExpandEntityReferences(false);
      return factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
    } catch (Exception ignored) {
      // A malformed optional manifest must not reject an otherwise valid package.
      return null;
    }
  }

  private static String manifestPlatform(org.w3c.dom.Document manifest) {
    if (manifest != null
        && manifest.getElementsByTagName("Identity").item(0) instanceof org.w3c.dom.Element identity) {
      String value = identity.getAttribute("TargetPlatform");
      return value.isBlank() ? null : value.trim();
    }
    return null;
  }

  private static boolean manifestPrerelease(org.w3c.dom.Document manifest) {
    if (manifest == null) return false;
    org.w3c.dom.NodeList properties = manifest.getElementsByTagName("Property");
    for (int i = 0; i < properties.getLength(); i++) {
      if (properties.item(i) instanceof org.w3c.dom.Element property
          && "Microsoft.VisualStudio.Code.PreRelease".equals(property.getAttribute("Id"))) {
        return "true".equalsIgnoreCase(property.getAttribute("Value").trim());
      }
    }
    return false;
  }

  private static void validateEntryName(String name) {
    if (name == null || name.isBlank() || name.startsWith("/") || name.startsWith("\\")
        || name.indexOf('\0') >= 0) {
      throw new RepositoryExceptions.BadRequestException("Unsafe VSIX entry");
    }
    String normalized = name.replace('\\', '/');
    for (String segment : normalized.split("/", -1)) {
      if (segment.equals(".") || segment.equals("..")) {
        throw new RepositoryExceptions.BadRequestException("Unsafe VSIX entry");
      }
    }
    if (normalized.codePoints().anyMatch(ch -> ch < 0x20 || ch == 0x7f)) {
      throw new RepositoryExceptions.BadRequestException("Unsafe VSIX entry");
    }
  }

  private static String safeFileName(String value) {
    String fileName = value.replace('\\', '/');
    int slash = fileName.lastIndexOf('/');
    if (slash >= 0) fileName = fileName.substring(slash + 1);
    if (fileName.isBlank() || fileName.contains("..")) {
      throw new RepositoryExceptions.BadRequestException("Invalid VSIX file name");
    }
    return fileName;
  }

  private static byte[] readBounded(InputStream input, int limit) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buffer = new byte[8192];
    int total = 0;
    for (int read; (read = input.read(buffer)) >= 0;) {
      total += read;
      if (total > limit) {
        throw new RepositoryExceptions.BadRequestException("VSIX package.json is too large");
      }
      out.write(buffer, 0, read);
    }
    return out.toByteArray();
  }

  private static String string(Object value) {
    return value == null ? null : value.toString();
  }

  private static String firstNonBlank(String first, String second) {
    return first != null && !first.isBlank() ? first : second;
  }

  record Inspected(
      String namespace,
      String name,
      String version,
      String targetPlatform,
      boolean prerelease,
      String fileName,
      String displayName,
      String description,
      Map<String, Object> packageJson,
      Map<String, String> files) {

    Inspected {
      files = files == null ? Map.of() : Map.copyOf(files);
    }

    Inspected(
        String namespace,
        String name,
        String version,
        String targetPlatform,
        boolean prerelease,
        String fileName,
        String displayName,
        String description,
        Map<String, Object> packageJson) {
      this(namespace, name, version, targetPlatform, prerelease, fileName, displayName,
          description, packageJson, Map.of());
    }
  }
}
