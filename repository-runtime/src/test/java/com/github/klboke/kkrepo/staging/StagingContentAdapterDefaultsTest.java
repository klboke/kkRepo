package com.github.klboke.kkrepo.staging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.InputStream;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class StagingContentAdapterDefaultsTest {

  @Test
  void defaultHooksKeepTheGenericBehaviour() {
    StagingContentAdapter adapter = new MinimalAdapter();
    RepositoryRuntime runtime = mock(RepositoryRuntime.class);
    StagingItemRecord item = mock(StagingItemRecord.class);
    StagingBlobSource source = mock(StagingBlobSource.class);
    AssetBlobRecord blob = mock(AssetBlobRecord.class);

    assertFalse(adapter.supportsPublication("any/path"));
    assertTrue(adapter.stageRequest(runtime, "path", null, "alice", "127.0.0.1").isEmpty());
    assertTrue(adapter.promote(runtime, item, source, "alice", "127.0.0.1").isEmpty());
    assertTrue(adapter.promote(runtime, item, blob, source, "alice", "127.0.0.1").isEmpty());
    assertTrue(adapter.materializeBeforePromotion());
    assertTrue(adapter.generatedMetadata(runtime, 1L, "path", false).isEmpty());
    assertTrue(adapter.generatedMetadata(runtime, 1L, "path", true, "http://localhost/").isEmpty());
    assertFalse(adapter.generatedMetadataPreferred(runtime, "path"));
    assertNull(adapter.validateItem(mock(RepositoryRecord.class), item, mock(AssetRecord.class)));
  }

  private static final class MinimalAdapter implements StagingContentAdapter {
    @Override
    public boolean supports(RepositoryFormat format) {
      return false;
    }

    @Override
    public Optional<String> normalizePath(String rawPath) {
      return Optional.empty();
    }

    @Override
    public StagedUpload stage(RepositoryRuntime runtime, String requestedPath, InputStream body,
        String contentType, String actor, String ip) {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean delete(RepositoryRuntime runtime, String path) {
      return false;
    }
  }
}
