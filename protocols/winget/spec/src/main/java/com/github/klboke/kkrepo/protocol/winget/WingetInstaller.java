package com.github.klboke.kkrepo.protocol.winget;

import static com.github.klboke.kkrepo.protocol.winget.WingetProtocol.key;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.regex.Pattern;

/** A local filename always comes from the validated manifest. A client cannot supply a download URL. */
public record WingetInstaller(String version, String path, String sha256, String url, ObjectNode item) {
  private static final int MAX_STEM = 181;
  private static final Pattern FILE = Pattern.compile(
      "(?i)[a-z0-9_+-][a-z0-9_+.~-]{0," + (MAX_STEM - 1) + "}[.](?:msi|exe|msix|msixbundle|appx|appxbundle|zip)");

  public static boolean filename(String name) {
    return FILE.matcher(name).matches();
  }

  public String manifestPath() {
    return path.substring(0, path.lastIndexOf('/') + 1) + "manifest.json";
  }

  public static boolean isDownload(JsonNode item) {
    // Store entries use MSStoreProductIdentifier and have no validated download URL.
    return !"msstore".equals(item.path("InstallerType").asText()) && item.hasNonNull("InstallerUrl");
  }

  public static List<WingetInstaller> files(ObjectNode document) {
    if (document == null) return List.of();
    String id = document.path("PackageIdentifier").asText();
    List<WingetInstaller> result = new ArrayList<>();
    for (var part : document.path("Versions")) {
      String version = part.path("PackageVersion").asText();
      var byName = new HashMap<String, String>();
      List<WingetInstaller> entries = new ArrayList<>();
      for (var node : part.path("Installers")) {
        if (!isDownload(node) || node.hasNonNull("Authentication")) continue;
        String url = node.get("InstallerUrl").asText();
        URI uri = URI.create(url);
        String path = uri.getRawPath();
        String name = path.substring(path.lastIndexOf('/') + 1);
        if (!filename(name)) continue;
        String hash = key(node.path("InstallerSha256").asText());
        byName.merge(key(name), hash, (a, b) -> a.equals(b) ? a : "");
        entries.add(new WingetInstaller(version, name, hash, url, (ObjectNode) node));
      }
      for (var entry : entries) {
        String name = entry.path();
        // Different architectures can share a basename. Keep the digest and extension intact
        // while fitting the same filename limit used by downloads and asset cleanup.
        if (byName.get(key(name)).isEmpty()) {
          String prefix = entry.sha256() + "-";
          int dot = name.lastIndexOf('.');
          name = prefix + name.substring(0, Math.min(dot, MAX_STEM - prefix.length())) + name.substring(dot);
        }
        result.add(new WingetInstaller(version, id + "/" + version + "/" + name,
            entry.sha256(), entry.url(), entry.item()));
      }
    }
    return result;
  }
}
