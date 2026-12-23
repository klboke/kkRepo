package com.github.klboke.kkrepo.server.docker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestRecord;
import com.github.klboke.kkrepo.protocol.docker.DockerConstants;
import com.github.klboke.kkrepo.protocol.docker.DockerDigest;
import com.github.klboke.kkrepo.protocol.docker.DockerErrorCode;
import com.github.klboke.kkrepo.protocol.docker.DockerProtocolException;
import com.github.klboke.kkrepo.server.cache.GroupMemberAssetCache;
import com.github.klboke.kkrepo.server.cache.NexusCacheType;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheController;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.support.InMemorySharedCache;
import com.github.klboke.kkrepo.server.support.InMemoryVersionWatermark;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DockerGroupServiceTest {
  @Test
  void blobLookupUsesManifestHitMemberBeforeGroupOrder() {
    DockerHostedService hosted = mock(DockerHostedService.class);
    DockerManifestStore manifestStore = mock(DockerManifestStore.class);
    GroupMemberAssetCache cache = new GroupMemberAssetCache(
        new InMemorySharedCache(),
        mock(RepositoryDao.class),
        new NexusLikeCacheController(new InMemoryVersionWatermark(), 60),
        true,
        60);
    DockerGroupService service = new DockerGroupService(hosted, mock(DockerProxyService.class), manifestStore, cache);
    RepositoryRuntime hostedOne = hostedRuntime(101L, "docker-hosted-one");
    RepositoryRuntime hostedTwo = hostedRuntime(102L, "docker-hosted-two");
    RepositoryRuntime group = groupRuntime(hostedOne, hostedTwo);
    String digestValue = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    DockerDigest digest = DockerDigest.parse(digestValue);
    DockerResponse manifestResponse = DockerResponse.noBody(200)
        .withHeader(DockerConstants.CONTENT_DIGEST_HEADER, digestValue);
    DockerResponse blobResponse = DockerResponse.noBody(200)
        .withHeader(DockerConstants.CONTENT_DIGEST_HEADER, digestValue);
    when(hosted.getManifest(hostedOne, "library/alpine", "latest", true))
        .thenThrow(new DockerProtocolException(DockerErrorCode.MANIFEST_UNKNOWN, "missing"));
    when(hosted.getManifest(hostedTwo, "library/alpine", "latest", true))
        .thenReturn(manifestResponse);
    when(manifestStore.getManifest(hostedTwo, "library/alpine", "latest"))
        .thenReturn(storedManifest(hostedTwo, "library/alpine", digestValue));
    when(hosted.getBlob(hostedTwo, "library/alpine", digest, true)).thenReturn(blobResponse);

    service.getManifest(group, "library/alpine", "latest", true);
    DockerResponse response = service.getBlob(group, "library/alpine", digest, true);

    assertEquals(digestValue, response.headers().get(DockerConstants.CONTENT_DIGEST_HEADER));
    verify(hosted).getBlob(hostedTwo, "library/alpine", digest, true);
    verify(hosted, never()).getBlob(hostedOne, "library/alpine", digest, true);
  }

  @Test
  void twoMemberGroupFallsBackToProxyWithoutAccessingTheHintCache() {
    var hosted = mock(DockerHostedService.class);
    var proxy = mock(DockerProxyService.class);
    var cache = mock(GroupMemberAssetCache.class);
    var service = new DockerGroupService(hosted, proxy, null, cache);
    var writer = hostedRuntime(1, "writer");
    var remote = mock(RepositoryRuntime.class);
    when(remote.type()).thenReturn(RepositoryType.PROXY);
    var group = spy(groupRuntime(writer, remote));
    when(group.dockerWritableMember()).thenReturn(writer.name());
    var digest = DockerDigest.sha256(new byte[]{1});
    var hit = DockerResponse.noBody(200);
    when(hosted.getBlob(writer, "team/app", digest, true))
        .thenThrow(new DockerProtocolException(DockerErrorCode.BLOB_UNKNOWN, "miss"));
    when(proxy.getBlob(remote, "team/app", digest, true)).thenReturn(hit);
    assertEquals(hit, service.getBlob(group, "team/app", digest, true));
    verify(hosted).getBlob(writer, "team/app", digest, true);

    var replacement = DockerResponse.noBody(200);
    when(hosted.getManifest(writer, "team/app", "latest", true))
        .thenThrow(new DockerProtocolException(DockerErrorCode.MANIFEST_UNKNOWN, "miss")).thenReturn(replacement);
    when(proxy.getManifest(remote, "team/app", "latest", true)).thenReturn(hit);
    assertEquals(hit, service.getManifest(group, "team/app", "latest", true));
    assertEquals(replacement, service.getManifest(group, "team/app", "latest", true));
    verify(proxy).getManifest(remote, "team/app", "latest", true);
    org.mockito.Mockito.verifyNoInteractions(cache);
  }

  @Test
  void writableGroupChecksWriterBeforeHintsAndRecoversFromStaleBlobHits() {
    var hosted = mock(DockerHostedService.class);
    var cache = new GroupMemberAssetCache(new InMemorySharedCache(), mock(RepositoryDao.class),
        new NexusLikeCacheController(new InMemoryVersionWatermark(), 60), true, 60);
    var service = new DockerGroupService(hosted, mock(DockerProxyService.class), null, cache);
    var writer = hostedRuntime(1, "writer");
    var middle = hostedRuntime(2, "middle");
    var last = hostedRuntime(3, "last");
    var group = spy(groupRuntime(writer, middle, last));
    when(group.dockerWritableMember()).thenReturn(writer.name());
    var digest = DockerDigest.sha256(new byte[]{1});
    var miss = new DockerProtocolException(DockerErrorCode.BLOB_UNKNOWN, "miss");
    var hit = DockerResponse.noBody(200);
    var fresh = DockerResponse.noBody(200);
    var fallback = DockerResponse.noBody(200);
    when(hosted.getBlob(writer, "team/app", digest, true)).thenThrow(miss).thenThrow(miss)
        .thenReturn(fresh).thenThrow(miss);
    when(hosted.getBlob(middle, "team/app", digest, true)).thenThrow(miss).thenReturn(fallback);
    when(hosted.getBlob(last, "team/app", digest, true)).thenReturn(hit, hit).thenThrow(miss);

    assertEquals(hit, service.getBlob(group, "team/app", digest, true));
    assertEquals(hit, service.getBlob(group, "team/app", digest, true));
    verify(hosted, times(1)).getBlob(middle, "team/app", digest, true);
    assertEquals(fresh, service.getBlob(group, "team/app", digest, true));
    assertEquals(fallback, service.getBlob(group, "team/app", digest, true));
    verify(hosted, times(4)).getBlob(writer, "team/app", digest, true);
    verify(hosted, times(3)).getBlob(last, "team/app", digest, true);
    verify(hosted, times(2)).getBlob(middle, "team/app", digest, true);
  }

  @Test
  void anotherReplicaInvalidatingTheGroupRestoresMemberOrderWithoutWaitingForTtl() {
    var hosted = mock(DockerHostedService.class);
    var versions = new InMemoryVersionWatermark();
    var cache = new GroupMemberAssetCache(new InMemorySharedCache(), mock(RepositoryDao.class),
        new NexusLikeCacheController(versions, 60), true, 60);
    var service = new DockerGroupService(hosted, mock(DockerProxyService.class), null, cache);
    var writer = hostedRuntime(1, "writer");
    var middle = hostedRuntime(2, "middle");
    var last = hostedRuntime(3, "last");
    var group = spy(groupRuntime(writer, middle, last));
    when(group.dockerWritableMember()).thenReturn(writer.name());
    var digest = DockerDigest.sha256(new byte[]{1});
    var miss = new DockerProtocolException(DockerErrorCode.BLOB_UNKNOWN, "miss");
    var firstHit = DockerResponse.noBody(200);
    var newHit = DockerResponse.noBody(200);
    when(hosted.getBlob(writer, "team/app", digest, true)).thenThrow(miss);
    when(hosted.getBlob(middle, "team/app", digest, true)).thenThrow(miss).thenReturn(newHit);
    when(hosted.getBlob(last, "team/app", digest, true)).thenReturn(firstHit);

    assertEquals(firstHit, service.getBlob(group, "team/app", digest, true));
    new NexusLikeCacheController(versions, 60).invalidateOrThrow(group.id(), NexusCacheType.CONTENT);
    assertEquals(newHit, service.getBlob(group, "team/app", digest, true));
    verify(hosted).getBlob(last, "team/app", digest, true);
  }

  @Test
  void writableGroupIgnoresHintsForFilteredMembersAndNeverRetriesForbiddenReads() {
    var hosted = mock(DockerHostedService.class);
    var cache = mock(GroupMemberAssetCache.class);
    var service = new DockerGroupService(hosted, mock(DockerProxyService.class), null, cache);
    var writer = hostedRuntime(1, "writer");
    var middle = hostedRuntime(2, "middle");
    var last = hostedRuntime(3, "last");
    var group = spy(groupRuntime(writer, middle, last));
    when(group.dockerWritableMember()).thenReturn(writer.name());
    var digest = DockerDigest.sha256(new byte[]{1});
    var generation = new GroupMemberAssetCache.Generation(group.id(), NexusCacheType.CONTENT, "current");
    when(cache.captureGeneration(group, NexusCacheType.CONTENT)).thenReturn(java.util.Optional.of(generation));
    when(cache.getIfCurrent(eq(group), any(), eq(NexusCacheType.CONTENT), eq(generation)))
        .thenReturn(java.util.Optional.of(4L));
    when(hosted.getBlob(writer, "team/app", digest, true))
        .thenThrow(new DockerProtocolException(DockerErrorCode.NAME_UNKNOWN, "miss"));
    when(hosted.getBlob(middle, "team/app", digest, true))
        .thenThrow(new DockerProtocolException(DockerErrorCode.DENIED, "denied", 403));
    assertEquals(403, assertThrows(DockerProtocolException.class,
        () -> service.getBlob(group, "team/app", digest, true)).status());
    verify(hosted, never()).getBlob(last, "team/app", digest, true);
  }

  @Test
  void manifestLookupPassesAcceptHeaderToMembers() {
    DockerHostedService hosted = mock(DockerHostedService.class);
    DockerGroupService service = new DockerGroupService(hosted, mock(DockerProxyService.class));
    RepositoryRuntime hostedOne = hostedRuntime(101L, "docker-hosted-one");
    RepositoryRuntime group = groupRuntime(hostedOne);
    List<String> accept = List.of(DockerConstants.MEDIA_TYPE_OCI_INDEX);
    String digestValue = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    DockerResponse manifestResponse = DockerResponse.noBody(200)
        .withHeader(DockerConstants.CONTENT_DIGEST_HEADER, digestValue);
    when(hosted.getManifest(hostedOne, "library/alpine", "latest", true, accept))
        .thenReturn(manifestResponse);

    DockerResponse response = service.getManifest(group, "library/alpine", "latest", true, accept);

    assertEquals(digestValue, response.headers().get(DockerConstants.CONTENT_DIGEST_HEADER));
    verify(hosted).getManifest(hostedOne, "library/alpine", "latest", true, accept);
  }

  @Test
  void tagListPushesCursorToMembersAndPaginatesMergedTags() {
    DockerHostedService hosted = mock(DockerHostedService.class);
    DockerGroupService service = new DockerGroupService(hosted, mock(DockerProxyService.class));
    RepositoryRuntime hostedOne = hostedRuntime(101L, "docker-hosted-one");
    RepositoryRuntime hostedTwo = hostedRuntime(102L, "docker-hosted-two");
    RepositoryRuntime group = groupRuntime(hostedOne, hostedTwo);
    when(hosted.tags(hostedOne, "library/alpine", "b", 3))
        .thenReturn(new DockerTagList("library/alpine", List.of("c", "e", "g"), false));
    when(hosted.tags(hostedTwo, "library/alpine", "b", 3))
        .thenReturn(new DockerTagList("library/alpine", List.of("d", "e"), false));

    DockerTagList page = service.tags(group, "library/alpine", "b", 2);

    assertEquals(List.of("c", "d"), page.tags());
    assertEquals(true, page.hasNext());
    verify(hosted).tags(hostedOne, "library/alpine", "b", 3);
    verify(hosted).tags(hostedTwo, "library/alpine", "b", 3);
    verify(hosted, never()).tags(hostedOne, "library/alpine", null, 1000);
  }

  @Test
  void catalogMergesMembersAndPaginatesByCursor() {
    DockerHostedService hosted = mock(DockerHostedService.class);
    DockerGroupService service = new DockerGroupService(hosted, mock(DockerProxyService.class));
    RepositoryRuntime hostedOne = hostedRuntime(101L, "docker-hosted-one");
    RepositoryRuntime hostedTwo = hostedRuntime(102L, "docker-hosted-two");
    RepositoryRuntime group = groupRuntime(hostedOne, hostedTwo);
    when(hosted.catalog(hostedOne, "library/alpine", 3))
        .thenReturn(new DockerCatalogList(List.of("team/app", "team/base", "z/late"), false));
    when(hosted.catalog(hostedTwo, "library/alpine", 3))
        .thenReturn(new DockerCatalogList(List.of("team/base", "team/side"), false));

    DockerCatalogList page = service.catalog(group, "library/alpine", 2);

    assertEquals(List.of("team/app", "team/base"), page.repositories());
    assertEquals(true, page.hasNext());
    verify(hosted).catalog(hostedOne, "library/alpine", 3);
    verify(hosted).catalog(hostedTwo, "library/alpine", 3);
  }

  private static RepositoryRuntime hostedRuntime(long id, String name) {
    return new RepositoryRuntime(
        id,
        name,
        RepositoryFormat.DOCKER,
        RepositoryType.HOSTED,
        "docker-hosted",
        true,
        1L,
        "ALLOW",
        null,
        null,
        true,
        null,
        null,
        null,
        true,
        null,
        false,
        null,
        null,
        List.of());
  }

  private static RepositoryRuntime groupRuntime(RepositoryRuntime... members) {
    return new RepositoryRuntime(
        999L,
        "docker-group",
        RepositoryFormat.DOCKER,
        RepositoryType.GROUP,
        "docker-group",
        true,
        1L,
        null,
        null,
        null,
        true,
        null,
        null,
        null,
        true,
        null,
        false,
        null,
        null,
        List.of(members));
  }

  private static DockerManifestStore.StoredManifest storedManifest(
      RepositoryRuntime runtime, String imageName, String digest) {
    Instant now = Instant.now();
    DockerManifestRecord manifest = new DockerManifestRecord(
        100L,
        runtime.id(),
        imageName,
        new byte[32],
        "sha256",
        digest,
        new byte[32],
        DockerConstants.MEDIA_TYPE_SCHEMA2_MANIFEST,
        null,
        null,
        null,
        200L,
        2,
        "user",
        "127.0.0.1",
        null,
        Map.of(),
        now,
        now);
    AssetRecord asset = new AssetRecord(
        200L,
        runtime.id(),
        null,
        300L,
        RepositoryFormat.DOCKER,
        "docker/manifests/" + imageName,
        new byte[32],
        imageName + "@" + digest,
        "MANIFEST",
        DockerConstants.MEDIA_TYPE_SCHEMA2_MANIFEST,
        2L,
        null,
        now,
        Map.of());
    AssetBlobRecord blob = new AssetBlobRecord(
        300L,
        runtime.blobStoreId(),
        "blob-ref",
        new byte[32],
        "object-key",
        new byte[32],
        null,
        digest.substring("sha256:".length()),
        null,
        2,
        DockerConstants.MEDIA_TYPE_SCHEMA2_MANIFEST,
        "user",
        "127.0.0.1",
        now,
        now,
        Map.of());
    return new DockerManifestStore.StoredManifest(manifest, asset, blob);
  }
}
