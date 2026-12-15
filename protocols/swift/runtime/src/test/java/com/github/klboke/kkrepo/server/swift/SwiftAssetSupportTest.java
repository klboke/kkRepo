package com.github.klboke.kkrepo.server.swift;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryReadPolicy;
import java.util.Optional;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SwiftAssetSupportTest {
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void checksTheSourceAssetAndBlobBeforeResolvingStorage(boolean headOnly) {
    var assets = mock(AssetDao.class);
    var storages = mock(BlobStorageRegistry.class);
    var policy = mock(RepositoryReadPolicy.class);
    var support = new SwiftAssetSupport(assets, storages, mock(RawHostedService.class), policy);
    var asset = mock(AssetRecord.class);
    var blob = mock(AssetBlobRecord.class);
    when(asset.id()).thenReturn(11L);
    when(asset.repositoryId()).thenReturn(23L);
    when(blob.id()).thenReturn(37L);
    when(assets.findAssetWithBlobById(11L)).thenReturn(Optional.of(new AssetDao.AssetWithBlob(asset, blob)));
    var denied = new IllegalStateException("read denied");
    doThrow(denied).when(policy).beforeReadFromRepository(11L, 37L, 23L);

    assertSame(denied, assertThrows(IllegalStateException.class, () -> support.serve(23L, 11L, headOnly)));
    verifyNoInteractions(storages);
  }
}
