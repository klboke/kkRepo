package com.github.klboke.kkrepo.server.maven;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.protocol.maven.MavenConstants;
import com.github.klboke.kkrepo.protocol.maven.MavenContentType;
import com.github.klboke.kkrepo.protocol.maven.metadata.MavenMetadataXml;
import com.github.klboke.kkrepo.protocol.maven.path.Coordinates;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPath;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPathParser;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.staging.StagingContentAdapter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Staged Maven publication.
 *
 * <p>Like an ordinary PUT, promotion only publishes the requested path: checksum siblings are files
 * that the client uploads. The version list of an artifact is never staged, because freezing it
 * would drop the versions that other releases add in the meantime.
 */
@Component
final class MavenStagingContentAdapter implements StagingContentAdapter {
  private static final int MAX_METADATA_BYTES = 4 * 1024 * 1024;

  private final MavenPathParser parser = new MavenPathParser();
  private final RawHostedService blobs;
  private final MavenHostedService hosted;

  MavenStagingContentAdapter(RawHostedService blobs, MavenHostedService hosted) {
    this.blobs = blobs;
    this.hosted = hosted;
  }

  @Override
  public boolean supports(RepositoryFormat format) {
    return format == RepositoryFormat.MAVEN2;
  }

  @Override
  public String normalizePath(String rawPath) {
    if (rawPath == null || rawPath.isEmpty()) {
      throw new RepositoryExceptions.NotFoundException("Missing path");
    }
    return parser.parsePath(rawPath).path();
  }

  @Override
  public Optional<StagedUpload> stage(RepositoryRuntime runtime, String requestedPath,
      InputStream body, String contentType, String actor, String ip) {
    MavenPath path = parser.parsePath(normalizePath(requestedPath));
    hosted.enforcePath(runtime, path);
    if (path.fileName().startsWith(MavenConstants.METADATA_FILENAME)) {
      discardMetadata(path, body);
      return Optional.empty();
    }
    String type = contentType != null ? contentType : MavenContentType.forFileName(path.fileName());
    AssetBlobRecord blob = blobs.storeStagedBlob(runtime, path.path(), body, type, actor, ip);
    return Optional.of(new StagedUpload(blob, path.path(), type));
  }

  /** Accepts only metadata that the server generates itself after promotion. */
  private void discardMetadata(MavenPath path, InputStream body) {
    if (!hosted.isArtifactMetadata(path)) throw unsupportedMetadata(path);
    try {
      if (path.isHash()) {
        body.transferTo(OutputStream.nullOutputStream());
        return;
      }
      byte[] xml = body.readNBytes(MAX_METADATA_BYTES + 1);
      if (xml.length > MAX_METADATA_BYTES) {
        throw new RepositoryExceptions.BadRequestException("Maven metadata is too large");
      }
      // A group and an artifact can share this path. Only the content tells plugin metadata apart.
      MavenMetadataXml.Parsed metadata;
      try {
        metadata = MavenMetadataXml.read(xml);
      } catch (IOException invalid) {
        throw new RepositoryExceptions.BadRequestException("Invalid Maven metadata: " + path.path());
      }
      if (metadata.artifactId == null || !metadata.plugins.isEmpty()) {
        throw unsupportedMetadata(path);
      }
    } catch (IOException error) {
      throw new UncheckedIOException(error);
    }
  }

  private static ResponseStatusException unsupportedMetadata(MavenPath path) {
    return new ResponseStatusException(HttpStatus.CONFLICT,
        "Staging only supports the metadata of an artifact, not " + path.path());
  }

  @Override
  public String refusal(RepositoryRuntime runtime, String path, boolean exists) {
    MavenPath parsed = parser.parsePath(path);
    try {
      hosted.enforcePath(runtime, parsed);
    } catch (RepositoryExceptions.LayoutPolicyViolation
        | RepositoryExceptions.VersionPolicyViolation refused) {
      return refused.getMessage();
    }
    return hosted.canWrite(runtime, parsed, exists)
        ? null : "Write policy " + runtime.writePolicy() + " forbids writing " + path;
  }

  @Override
  public boolean publish(
      RepositoryRuntime runtime, StagingItemRecord item, AssetBlobRecord blob, boolean replace) {
    return hosted.linkBlob(
        runtime, parser.parsePath(item.logicalPath()), blob, item.contentType(), replace);
  }

  @Override
  public void published(RepositoryRuntime runtime, Collection<StagingItemRecord> items) {
    artifacts(items).values().forEach(path -> hosted.rebuildArtifactMetadata(runtime, path));
  }

  @Override
  public Set<String> generatedPaths(Collection<StagingItemRecord> items) {
    return artifacts(items).keySet();
  }

  /** One file of each artifact, by the path of its version list. */
  private Map<String, MavenPath> artifacts(Collection<StagingItemRecord> items) {
    Map<String, MavenPath> artifacts = new LinkedHashMap<>();
    for (StagingItemRecord item : items) {
      MavenPath path = parser.parsePath(item.logicalPath());
      Coordinates coordinates = path.coordinates();
      if (coordinates == null || path.isSubordinate()) continue;
      artifacts.putIfAbsent(coordinates.groupId().replace('.', '/') + "/"
          + coordinates.artifactId() + "/" + MavenConstants.METADATA_FILENAME, path);
    }
    return artifacts;
  }
}
