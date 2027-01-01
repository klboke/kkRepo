package com.github.klboke.kkrepo.server.raw;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.WritePolicy;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.staging.StagingContentAdapter;
import java.io.InputStream;
import java.util.Optional;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;

/** Staged Raw publication. */
@Component
final class RawStagingContentAdapter implements StagingContentAdapter {
  private final RawHostedService hosted;

  RawStagingContentAdapter(RawHostedService hosted) {
    this.hosted = hosted;
  }

  @Override
  public boolean supports(RepositoryFormat format) {
    return format == RepositoryFormat.RAW;
  }

  @Override
  public String normalizePath(String rawPath) {
    return RawHostedService.normalizeAssetPath(rawPath);
  }

  @Override
  public Optional<StagedUpload> stage(RepositoryRuntime runtime, String requestedPath,
      InputStream body, String contentType, String actor, String ip) {
    String path = normalizePath(requestedPath);
    String type = contentType == null || contentType.isBlank()
        ? MediaType.APPLICATION_OCTET_STREAM_VALUE : contentType;
    AssetBlobRecord blob = hosted.storeStagedBlob(runtime, path, body, type, actor, ip);
    return Optional.of(new StagedUpload(blob, path, type));
  }

  @Override
  public String refusal(RepositoryRuntime runtime, String path, boolean exists) {
    WritePolicy policy = WritePolicy.parse(runtime.writePolicy());
    boolean allowed = exists ? policy.checkUpdateAllowed() : policy.checkCreateAllowed();
    return allowed ? null : "Write policy " + policy + " forbids writing " + path;
  }

  @Override
  public boolean publish(
      RepositoryRuntime runtime, StagingItemRecord item, AssetBlobRecord blob, boolean replace) {
    return hosted.publishStagedBlob(
        runtime, item.logicalPath(), blob, item.contentType(), replace);
  }
}
