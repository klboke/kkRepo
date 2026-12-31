package com.github.klboke.kkrepo.server.docker;

import static com.github.klboke.kkrepo.protocol.docker.DockerConstants.CONTENT_DIGEST_HEADER;
import static com.github.klboke.kkrepo.protocol.docker.DockerConstants.MEDIA_TYPE_OCI_INDEX;
import static com.github.klboke.kkrepo.protocol.docker.DockerConstants.MEDIA_TYPE_OCI_MANIFEST;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestRecord;
import com.github.klboke.kkrepo.protocol.docker.DockerDigest;
import com.github.klboke.kkrepo.server.docker.DockerImageImportService.Selection;
import com.github.klboke.kkrepo.server.runtime.RepositoryPathPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class DockerImageImportServiceTest {
  private final RepositoryRuntimeRegistry registry = mock(RepositoryRuntimeRegistry.class);
  private final RepositoryPathPolicy routing = mock(RepositoryPathPolicy.class);
  private final DockerProxyService proxy = mock(DockerProxyService.class);
  private final DockerRegistryDao dao = mock(DockerRegistryDao.class);
  private final DockerBlobStore blobs = mock(DockerBlobStore.class);
  private final DockerManifestStore manifests = mock(DockerManifestStore.class);
  private final DockerTransferLimiter transfers = new DockerTransferLimiter(1, 1);
  private final RepositoryRuntime source = repository(1L, "upstream", RepositoryType.PROXY);
  private final RepositoryRuntime target = repository(2L, "local", RepositoryType.HOSTED);
  private final AuthenticatedSubject subject = new AuthenticatedSubject("Local", "operator", "local", null,
      new PermissionSubject("Local", "operator", Set.of(), null));
  private final byte[] config = "{}".getBytes(UTF_8);
  private final DockerDigest blob = DockerDigest.sha256(config);
  private final byte[] image = ("""
      {"schemaVersion":2,"config":{"digest":"%s","size":2},"layers":[]}
      """).formatted(blob).getBytes(UTF_8);
  private final String digest = DockerDigest.sha256(image).value();
  private PermissionAction denied;
  private final DockerImageImportService service = new DockerImageImportService(
      registry, (s, p) -> p.action() == denied ? AccessDecision.deny("denied") : AccessDecision.allow(),
      routing, proxy, new DockerManifestParser(new ObjectMapper()), dao, blobs, manifests, transfers);

  private RepositoryRuntime repository(long id, String name, RepositoryType type) {
    RepositoryRuntime runtime = mock(RepositoryRuntime.class);
    when(runtime.id()).thenReturn(id);
    when(runtime.blobStoreId()).thenReturn(id);
    when(runtime.name()).thenReturn(name);
    when(runtime.format()).thenReturn(RepositoryFormat.DOCKER);
    when(runtime.type()).thenReturn(type);
    when(runtime.online()).thenReturn(true);
    when(runtime.writePolicy()).thenReturn("ALLOW");
    when(registry.resolve(name)).thenReturn(Optional.of(runtime));
    when(registry.resolveFreshById(id)).thenReturn(Optional.of(runtime));
    when(routing.forInternalRead(eq(runtime), anyString())).thenReturn(runtime);
    return runtime;
  }

  private static DockerResponse response(byte[] bytes, String type) {
    return DockerResponse.body(200, () -> new ByteArrayInputStream(bytes), bytes.length, type, null)
        .withHeader(CONTENT_DIGEST_HEADER, DockerDigest.sha256(bytes).value());
  }

  private Selection selection(String preview) {
    return new Selection("upstream", "local", "team/image", "stable", "mirror/app", preview);
  }

  private DockerImageImportService.Result run(String preview) {
    return service.run(selection(preview), subject, "192.0.2.1", preview != null);
  }

  @Test
  void previewAndApplyCheckTheApprovedDigestAndExistingTag() {
    when(proxy.getImportManifest(source, "team/image", "stable")).thenReturn(response(image, MEDIA_TYPE_OCI_MANIFEST));
    assertEquals(new DockerImageImportService.Result(digest, "READY"), run(null));
    assertEquals(409, assertThrows(ResponseStatusException.class, () -> run(blob.value())).getStatusCode().value());
    var record = mock(DockerManifestRecord.class);
    when(record.digest()).thenReturn(digest, blob.value());
    when(dao.findManifestByTag(2L, "mirror/app", "stable")).thenReturn(Optional.of(record));
    assertEquals("UNCHANGED", run(digest).status());
    assertEquals("CONFLICT", run(digest).status());
    verifyNoInteractions(blobs, manifests);
    assertEquals(new DockerTransferLimiter.Snapshot(1, 0, 1, 0), transfers.snapshot());
  }

  @Test
  void copiesAllPlatformsOnceBeforePublishingTheOriginalIndex() {
    byte[] second = (new String(image, UTF_8) + " ").getBytes(UTF_8);
    String other = DockerDigest.sha256(second).value();
    byte[] index = ("""
        {"schemaVersion":2,"manifests":[{"digest":"%s","size":%d},{"digest":"%s","size":%d}]}
        """).formatted(digest, image.length, other, second.length).getBytes(UTF_8);
    when(proxy.getImportManifest(source, "team/image", "stable")).thenReturn(response(index, MEDIA_TYPE_OCI_INDEX));
    when(proxy.getImportManifest(source, "team/image", digest)).thenReturn(response(image, MEDIA_TYPE_OCI_MANIFEST));
    when(proxy.getImportManifest(source, "team/image", other)).thenReturn(response(second, MEDIA_TYPE_OCI_MANIFEST));
    when(proxy.getBlob(source, "team/image", blob, false)).thenReturn(response(config, "application/json"));
    assertEquals("IMPORTED", run(DockerDigest.sha256(index).value()).status());
    verify(routing).forInternalRead(source, "/v2/team/image/manifests/stable");
    verify(routing).forInternalRead(source, "/v2/team/image/manifests/" + other);
    verify(routing).forInternalRead(source, "/v2/team/image/blobs/" + blob);
    var order = inOrder(blobs, manifests);
    order.verify(blobs).putVerifiedBlob(eq(target), eq(blob), any(InputStream.class), eq(2L),
        eq("application/json"), eq("operator"), eq("192.0.2.1"));
    order.verify(manifests).putManifest(target, "mirror/app", digest, image,
        MEDIA_TYPE_OCI_MANIFEST, "operator", "192.0.2.1", true);
    order.verify(manifests).putManifest(target, "mirror/app", other, second,
        MEDIA_TYPE_OCI_MANIFEST, "operator", "192.0.2.1", true);
    order.verify(manifests).importTag(target, "mirror/app", "stable", index,
        MEDIA_TYPE_OCI_INDEX, "operator", "192.0.2.1");
    verifyNoMoreInteractions(blobs, manifests);
  }

  @Test
  void deniesInvalidRoutesAndInsufficientRightsBeforeFetching() {
    for (String invalid : new String[]{"https://upstream.test", "a?q", "a%2fb", "../b", "a:tag", "a b"}) {
      var selection = new Selection("upstream", "local", invalid, "v1", "", null);
      assertThrows(ResponseStatusException.class, () -> service.run(selection, subject, null, false));
    }
    for (PermissionAction action : Set.of(PermissionAction.ADD, PermissionAction.EDIT, PermissionAction.READ)) {
      denied = action;
      assertEquals(403, assertThrows(ResponseStatusException.class, () -> run(digest)).getStatusCode().value());
    }
    denied = null;
    when(target.writePolicy()).thenReturn("DENY");
    assertThrows(ResponseStatusException.class, () -> run(digest));
    when(target.online()).thenReturn(false);
    assertThrows(ResponseStatusException.class, () -> run(null));
    when(target.online()).thenReturn(true);
    when(target.type()).thenReturn(RepositoryType.GROUP);
    assertThrows(ResponseStatusException.class, () -> run(null));
    verifyNoInteractions(proxy, blobs, manifests);
  }

  @Test
  void missingRepositoryAndBusyTransferFailBeforeAnyNetworkRequest() {
    var missing = new Selection(null, "local", "team/image", "stable", null, null);
    assertEquals(400, assertThrows(ResponseStatusException.class,
        () -> service.run(missing, subject, null, false)).getStatusCode().value());
    try (var slot = transfers.tryAcquire(DockerTransferLimiter.TransferKind.UPLOAD)) {
      assertEquals(429, assertThrows(ResponseStatusException.class, () -> run(digest)).getStatusCode().value());
    }
    verifyNoInteractions(proxy, blobs, manifests);
    assertEquals(new DockerTransferLimiter.Snapshot(1, 0, 1, 0), transfers.snapshot());
  }

  @Test
  void interruptedManifestReadReleasesPermitsAndHidesTransportDetails() {
    var broken = new InputStream() {
      @Override public int read() throws IOException {
        throw new IOException("upstream diagnostic");
      }
    };
    when(proxy.getImportManifest(source, "team/image", "stable"))
        .thenReturn(DockerResponse.body(200, () -> broken, -1, MEDIA_TYPE_OCI_MANIFEST, null));
    var failure = assertThrows(ResponseStatusException.class, () -> run(digest));
    assertEquals(502, failure.getStatusCode().value());
    assertEquals("Docker image transfer failed", failure.getReason());
    assertEquals(new DockerTransferLimiter.Snapshot(1, 0, 1, 0), transfers.snapshot());
    verifyNoInteractions(blobs, manifests);
  }

  @Test
  void changedTargetStorePreventsPublication() {
    when(proxy.getImportManifest(source, "team/image", "stable")).thenReturn(response(image, MEDIA_TYPE_OCI_MANIFEST));
    when(proxy.getBlob(source, "team/image", blob, false)).thenReturn(response(config, "application/json"));
    var changed = mock(RepositoryRuntime.class);
    when(changed.name()).thenReturn("local");
    when(changed.id()).thenReturn(2L);
    when(changed.blobStoreId()).thenReturn(7L);
    when(changed.format()).thenReturn(RepositoryFormat.DOCKER);
    when(changed.type()).thenReturn(RepositoryType.HOSTED);
    when(changed.online()).thenReturn(true);
    when(registry.resolveFreshById(target.id())).thenReturn(Optional.of(target)).thenReturn(Optional.of(changed));
    assertEquals(409, assertThrows(ResponseStatusException.class, () -> run(digest)).getStatusCode().value());
    verifyNoInteractions(manifests);
  }

  @Test
  void rechecksAccessBeforePublishingAfterALongTransfer() {
    when(proxy.getImportManifest(source, "team/image", "stable")).thenReturn(response(image, MEDIA_TYPE_OCI_MANIFEST));
    when(proxy.getBlob(source, "team/image", blob, false)).thenAnswer(call -> {
      denied = PermissionAction.EDIT;
      return response(config, "application/json");
    });
    assertEquals(403, assertThrows(ResponseStatusException.class, () -> run(digest)).getStatusCode().value());
    verifyNoInteractions(manifests);
  }

  @Test
  void missingPreviewAndBlockedLayersNeverPublish() {
    assertThrows(ResponseStatusException.class, () -> service.run(selection(null), subject, null, true));
    verifyNoInteractions(proxy);
    when(proxy.getImportManifest(source, "team/image", "stable")).thenReturn(response(image, MEDIA_TYPE_OCI_MANIFEST));
    when(routing.forInternalRead(source, "/v2/team/image/blobs/" + blob)).thenThrow(new RepositoryPathPolicy.Blocked());
    assertThrows(RepositoryPathPolicy.Blocked.class, () -> run(digest));
    verifyNoInteractions(blobs, manifests);
  }

  @Test
  void neverCoercesInvalidDescriptorSizes() {
    for (String size : new String[]{"-1", "2.9", "\"2\"", "18446744073709551618"}) {
      String json = """
          {"schemaVersion":2,"config":{"digest":"%s","size":%s},"layers":[]}
          """.formatted(blob, size);
      when(proxy.getImportManifest(source, "team/image", "stable"))
          .thenReturn(response(json.getBytes(UTF_8), MEDIA_TYPE_OCI_MANIFEST));
      assertThrows(ResponseStatusException.class, () -> run(null));
    }
    verifyNoInteractions(blobs, manifests);
  }

  @Test
  void rejectsMalformedDescriptorsOrMismatchedChildren() {
    for (String json : new String[]{"null", "{}", "{\"schemaVersion\":2,\"manifests\":[false]}",
        "{\"schemaVersion\":2,\"manifests\":[{\"digest\":\"" + blob + "\",\"size\":2}]}"}) {
      byte[] index = json.getBytes(UTF_8);
      when(proxy.getImportManifest(source, "team/image", "stable")).thenReturn(response(index, MEDIA_TYPE_OCI_INDEX));
      when(proxy.getImportManifest(source, "team/image", blob.value())).thenReturn(response(image, MEDIA_TYPE_OCI_MANIFEST));
      assertThrows(ResponseStatusException.class, () -> run(DockerDigest.sha256(index).value()));
    }
    verifyNoInteractions(blobs, manifests);
  }
}
