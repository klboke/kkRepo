package com.github.klboke.kkrepo.server.docker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.AccessDecisionService;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerUploadDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerUploadSessionRecord;
import com.github.klboke.kkrepo.protocol.docker.DockerDigest;
import com.github.klboke.kkrepo.protocol.docker.DockerErrorCode;
import com.github.klboke.kkrepo.protocol.docker.DockerManifestDescriptor;
import com.github.klboke.kkrepo.protocol.docker.DockerPathParser;
import com.github.klboke.kkrepo.protocol.docker.DockerProtocolException;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockHttpServletRequest;

class DockerGroupDeploymentTest {
  private final RepositoryDao catalog = mock(RepositoryDao.class);
  private final RepositoryRuntimeRegistry registry = new RepositoryRuntimeRegistry(catalog, 0);
  private final AccessDecisionService access = mock(AccessDecisionService.class);
  private final DockerUploadDao sessions = mock(DockerUploadDao.class);
  private final DockerUploadService uploads = mock(DockerUploadService.class);
  private final DockerGroupReferences references = mock(DockerGroupReferences.class);
  private final DockerHostedService hosted = mock(DockerHostedService.class);
  private final DockerGroupDeployment deployment =
      new DockerGroupDeployment(registry, access, sessions, uploads, hosted, references);
  private final PermissionSubject permissions = new PermissionSubject("local", "ci", Set.of(), "ci");
  private final AuthenticatedSubject user = new AuthenticatedSubject("local", "ci", "local", null, permissions);
  private final DockerPathParser parser = new DockerPathParser();
  private RepositoryRuntime entry;

  @BeforeEach
  void setup() {
    var group = new RepositoryRecord(1L, "images", RepositoryFormat.DOCKER, RepositoryType.GROUP,
        "docker-group", true, 1L, null, null, null, null, null, true,
        Map.of("group", Map.of("writableMember", "private"),
            "docker", Map.of("connectorPublicUrl", "https://images.example.com")));
    when(catalog.findById(1L)).thenReturn(Optional.of(group));
    when(catalog.findByName("images")).thenReturn(Optional.of(group));
    when(catalog.listMembers(1L)).thenReturn(List.of(writer(true, "ALLOW")));
    when(access.decide(eq(permissions), any())).thenReturn(AccessDecision.allow());
    entry = registry.resolve("images").orElseThrow();
  }

  private RepositoryRecord writer(boolean online, String policy) {
    return new RepositoryRecord(2L, "private", RepositoryFormat.DOCKER, RepositoryType.HOSTED,
        "docker-hosted", online, 1L, null, null, null, null, policy, true,
        Map.of("docker", Map.of("connectorPublicUrl", "https://private.example.com")));
  }

  @ParameterizedTest
  @CsvSource({"images,ADD,blobs/uploads/", "private,ADD,blobs/uploads/",
      "images,EDIT,manifests/v1", "private,EDIT,manifests/v1"})
  void requiresBothEntryAndHostedPermissions(String repository, PermissionAction action, String suffix) {
    when(access.decide(permissions, new RepositoryPermission(repository, RepositoryFormat.DOCKER, "team/app", action)))
        .thenReturn(AccessDecision.deny("test"));
    var failure = assertThrows(DockerProtocolException.class,
        () -> deployment.resolve(entry, parser.parse("team/app/" + suffix), user));
    assertEquals(DockerErrorCode.DENIED, failure.code());
    verifyNoInteractions(uploads, hosted, references);
  }

  @Test
  void checksCurrentPolicyAndAvailabilityEvenWithAStaleEntrySnapshot() {
    var path = parser.parse("team/app/blobs/uploads/");
    when(catalog.listMembers(1L)).thenReturn(List.of(writer(false, "ALLOW")));
    assertEquals(403, assertThrows(DockerProtocolException.class,
        () -> deployment.resolve(entry, path, user)).status());
    when(catalog.listMembers(1L)).thenReturn(List.of(writer(true, "DENY")));
    var route = deployment.resolve(entry, path, user);
    assertEquals(403, assertThrows(DockerProtocolException.class,
        () -> deployment.start(route, path.imageName(), null, null, null, "local")).status());
    when(catalog.listMembers(1L)).thenReturn(List.of());
    assertEquals(405, assertThrows(DockerProtocolException.class,
        () -> deployment.resolve(entry, path, user)).status());
    verifyNoInteractions(uploads, hosted, references);
  }

  @Test
  void uploadStatusUsesOnlyTheSessionAlreadyValidatedForThisGroup() {
    var record = mock(DockerUploadSessionRecord.class);
    when(record.repositoryId()).thenReturn(2L);
    when(record.imageName()).thenReturn("team/app");
    when(record.attributes()).thenReturn(Map.of(DockerUploadService.ENTRY_GROUP, 1L));
    when(sessions.findSession("session")).thenReturn(Optional.of(record));
    when(uploads.statusFromSession(entry.members().getFirst(), record))
        .thenReturn(new DockerUploadService.UploadStatus("session", 0, 10, false, null));
    var status = controller().get(request("GET", "/v2/team/app/blobs/uploads/session"), 10, null, null);
    assertEquals(204, status.getStatusCode().value());
    assertEquals("0-9", status.getHeaders().getFirst("Range"));
    verify(sessions).findSession("session");
    verifyNoInteractions(hosted);
  }

  @Test
  void uploadCannotMoveAcrossGroupsOrImagesEvenWhenTheHostedMemberIsShared() throws Exception {
    var record = mock(DockerUploadSessionRecord.class);
    when(record.repositoryId()).thenReturn(2L);
    when(record.imageName()).thenReturn("team/app");
    when(record.attributes()).thenReturn(Map.of(DockerUploadService.ENTRY_GROUP, 3));
    when(sessions.findSession("session")).thenReturn(Optional.of(record));
    var controller = controller();
    var status = request("GET", "/v2/team/app/blobs/uploads/session");
    assertEquals(DockerErrorCode.BLOB_UPLOAD_UNKNOWN, assertThrows(DockerProtocolException.class,
        () -> controller.get(status, 10, null, null)).code());
    when(record.attributes()).thenReturn(Map.of(DockerUploadService.ENTRY_GROUP, 1));
    var patch = request("PATCH", status.getRequestURI());
    patch.setContent(new byte[]{1});
    when(hosted.appendUpload(eq(entry.members().getFirst()), eq("session"), any(), eq(1L), eq("0-0")))
        .thenReturn(new DockerUploadService.UploadStatus("session", 0, 1, false, null));
    assertEquals(202, controller.patch(patch, "0-0").getStatusCode().value());
    assertThrows(DockerProtocolException.class,
        () -> controller.delete(request("DELETE", "/v2/team/other/blobs/uploads/session")));
    when(hosted.cancelUpload(entry.members().getFirst(), "session")).thenReturn(DockerResponse.noBody(204));
    assertEquals(204, controller.delete(request("DELETE", status.getRequestURI())).getStatusCode().value());
  }

  @Test
  void missingLayersRequireReadAndBlobAddInAdditionToManifestEdit() throws Exception {
    var input = new ByteArrayInputStream(new byte[0]);
    var path = parser.parse("team/app/manifests/v1");
    var route = deployment.resolve(entry, path, user);
    var missing = List.<DockerManifestDescriptor>of();
    when(hosted.putManifest(eq(route.writer()), eq("team/app"), eq("v1"), eq(input),
        eq("type"), eq(List.of()), eq("ci"), eq("local"), any())).thenAnswer(call -> {
          call.<java.util.function.Consumer<List<DockerManifestDescriptor>>>getArgument(8).accept(missing);
          return DockerResponse.noBody(201);
        });
    var read = new RepositoryPermission("images", RepositoryFormat.DOCKER, "team/app", PermissionAction.READ);
    when(access.decide(permissions, read)).thenReturn(AccessDecision.deny("test"), AccessDecision.allow());
    assertEquals(403, assertThrows(DockerProtocolException.class,
        () -> deployment.publish(route, path, input, "type", List.of(), "local")).status());
    verifyNoInteractions(references);
    assertEquals(201, deployment.publish(route, path, input, "type", List.of(), "local").status());
    verify(references).importMissing(entry, route.writer(), "team/app", missing, "ci", "local");
  }

  private DockerRegistryController controller() {
    var controller = new DockerRegistryController(registry, hosted, mock(DockerProxyService.class),
        mock(DockerGroupService.class), new DockerRangeSupport(), access, new ForwardedHeaderPolicy(""));
    controller.setDeployment(deployment);
    return controller;
  }

  private MockHttpServletRequest request(String method, String path) {
    var request = new MockHttpServletRequest(method, path);
    request.setAttribute(DockerConnectorConfiguration.CONNECTOR_REPOSITORY_ATTRIBUTE, "images");
    request.setAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE, user);
    DockerTarget.resolve(request, registry).bind(request);
    return request;
  }

  @Test
  void connectorLocationsKeepThePublicGroupUrlAndMountChecksTheSourceImage() {
    var controller = controller();
    var request = request("POST", "/v2/team/app/blobs/uploads/");
    when(access.decide(permissions, new RepositoryPermission("images", RepositoryFormat.DOCKER,
        "team/hidden", PermissionAction.READ))).thenReturn(AccessDecision.deny("test"));
    assertEquals(403, assertThrows(DockerProtocolException.class,
        () -> controller.post(request, "sha256:" + "a".repeat(64), "team/hidden")).status());
    verifyNoInteractions(uploads, references);
    when(uploads.start(eq(entry.members().getFirst()), eq("team/app"), eq(null), eq(null), eq(null),
        eq("ci"), any(), eq(1L))).thenReturn(new DockerUploadService.UploadStatus("session", 0, 0, false, null));
    assertEquals("https://images.example.com/v2/team/app/blobs/uploads/session",
        controller.post(request, null, null).getHeaders().getLocation().toString());

    var digest = DockerDigest.sha256(new byte[]{1});
    var writer = entry.members().getFirst();
    when(references.mountSource(entry, "team/source", digest)).thenReturn(writer);
    when(uploads.start(eq(writer), eq("team/app"), eq(digest.value()), eq("team/source"), eq(writer),
        eq("ci"), any(), eq(1L))).thenReturn(new DockerUploadService.UploadStatus(null, 0, 0, true, digest));
    assertEquals("https://images.example.com/v2/team/app/blobs/" + digest.value(),
        controller.post(request, digest.value(), "team/source").getHeaders().getLocation().toString());
  }
}
