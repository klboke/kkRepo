package com.github.klboke.kkrepo.server.architecture;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.xpath.XPathExpressionException;
import javax.xml.xpath.XPathFactory;
import javax.xml.xpath.XPathNodes;
import org.xml.sax.SAXException;

/** Source checks use the reactor's artifact IDs, independent of directory depth and leaf name. */
final class ProjectModules {
  static final Path ROOT = repositoryRoot();
  static final Map<String, Path> DIRECTORIES = readModules();

  private ProjectModules() {}

  static Path directory(String artifactId) {
    return Objects.requireNonNull(DIRECTORIES.get(artifactId), "Missing Maven module " + artifactId);
  }

  private static Path repositoryRoot() {
    for (Path path = Path.of("").toAbsolutePath(); path != null; path = path.getParent()) {
      if (Files.isRegularFile(path.resolve("pom.xml"))
          && Files.isRegularFile(path.resolve("server/pom.xml"))) {
        return path;
      }
    }
    throw new IllegalStateException("Cannot locate the repository root from " + Path.of("").toAbsolutePath());
  }

  private static Map<String, Path> readModules() {
    try {
      var factory = DocumentBuilderFactory.newDefaultInstance();
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      var parser = factory.newDocumentBuilder();
      var xpath = XPathFactory.newDefaultInstance().newXPath();
      var reactor = parser.parse(ROOT.resolve("pom.xml").toFile());
      var modules = new LinkedHashMap<String, Path>();
      for (var node : xpath.evaluateExpression("/project/modules/module", reactor, XPathNodes.class)) {
        Path directory = ROOT.resolve(node.getTextContent().strip()).normalize();
        var pom = parser.parse(directory.resolve("pom.xml").toFile());
        String artifactId = xpath.evaluate("/project/artifactId", pom).strip();
        if (artifactId.isEmpty() || modules.putIfAbsent(artifactId, directory) != null) {
          throw new IllegalStateException("Missing or duplicate artifact ID in " + directory);
        }
      }
      return Map.copyOf(modules);
    } catch (IOException | ParserConfigurationException | SAXException | XPathExpressionException e) {
      throw new IllegalStateException("Cannot read Maven modules under " + ROOT, e);
    }
  }
}
