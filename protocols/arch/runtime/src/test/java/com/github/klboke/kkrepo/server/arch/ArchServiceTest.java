package com.github.klboke.kkrepo.server.arch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.ArchSigningKeyDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.protocol.arch.ArchDesc;
import com.github.klboke.kkrepo.protocol.arch.ArchMediaTypes;
import com.github.klboke.kkrepo.protocol.arch.ArchPackageFilename;
import com.github.klboke.kkrepo.protocol.arch.ArchPath;
import com.github.klboke.kkrepo.protocol.arch.ArchPathParser;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.raw.RawProxyService;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ArchServiceTest {
  private final ComponentDao components = mock(ComponentDao.class);
  private final ArchAssetSupport assets = mock(ArchAssetSupport.class);
  private final ArchPackageInspector inspector = mock(ArchPackageInspector.class);
  private final ArchDatabase database = mock(ArchDatabase.class);
  private final RawProxyService proxy = mock(RawProxyService.class);
  private final ArchSigningService signing = mock(ArchSigningService.class);
  private final ArchService service = new ArchService(
      components, assets, inspector, database, proxy, signing);
  private final RepositoryRuntime runtime = new RepositoryRuntime(
      1L, "arch-hosted", RepositoryFormat.ARCH, RepositoryType.HOSTED, "arch-hosted", true,
      1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());

  @Test
  void replacingAPackageRemovesThePreviousSignature() throws Exception {
    String fileName = "demo-1.0.0-1-x86_64.pkg.tar.zst";
    ArchPackageFilename parsed = ArchPackageFilename.parse(fileName);
    when(assets.find(runtime, fileName)).thenReturn(Optional.of(mock(AssetRecord.class)));
    when(inspector.inspect(any(), eq(fileName), anyLong(), anyString(), anyString()))
        .thenReturn(new ArchPackageInspector.Inspected(parsed, desc(fileName)));
    when(assets.store(any(), any(), any(), anyString(), anyString(), anyString(), anyString(),
        anyLong(), anyString(), anyString(), anyBoolean())).thenReturn(true);

    service.publish(runtime, fileName, new ByteArrayInputStream(new byte[] {1}), "alice", "ip");

    verify(assets).delete(runtime, fileName + ".sig");
  }

  @Test
  void allowOncePublicationIsEnforcedAtomicallyAtTheFinalBinding() throws Exception {
    RepositoryRuntime allowOnce = allowOnceRuntime();
    String fileName = "demo-1.0.0-1-x86_64.pkg.tar.zst";
    ArchPackageFilename parsed = ArchPackageFilename.parse(fileName);
    when(assets.find(allowOnce, fileName)).thenReturn(Optional.empty());
    when(inspector.inspect(any(), eq(fileName), anyLong(), anyString(), anyString()))
        .thenReturn(new ArchPackageInspector.Inspected(parsed, desc(fileName)));
    // The existence pre-check passed, but another request won the atomic insert-if-absent
    // binding while this body was in flight.
    when(assets.store(any(), any(), any(), anyString(), anyString(), anyString(), anyString(),
        anyLong(), anyString(), anyString(), eq(true))).thenReturn(false);

    org.junit.jupiter.api.Assertions.assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.WritePolicyDenied.class,
        () -> service.publish(allowOnce, fileName,
            new ByteArrayInputStream(new byte[] {1}), "alice", "ip"));
    verify(assets, org.mockito.Mockito.never()).delete(any(), anyString());
  }

  @Test
  void allowOnceSignaturePublicationIsAlsoEnforcedAtomically() throws Exception {
    RepositoryRuntime allowOnce = allowOnceRuntime();
    String fileName = "demo-1.0.0-1-x86_64.pkg.tar.zst.sig";
    when(assets.find(allowOnce, fileName)).thenReturn(Optional.empty());
    when(assets.storeSignature(eq(allowOnce), eq(fileName), any(), anyString(), anyString(),
        eq(true))).thenReturn(false);

    org.junit.jupiter.api.Assertions.assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.WritePolicyDenied.class,
        () -> service.publishSignature(allowOnce, fileName,
            new ByteArrayInputStream(new byte[] {1, 2, 3}), "alice", "ip"));
  }

  @Test
  void stagedDatabaseReplacesLiveDescriptorsShadowedByTheStagedEdit() {
    com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord live =
        archComponent("demo", "1.0-1", "x86_64", "demo-1.0-1-x86_64.pkg.tar.zst");
    com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord staged =
        archComponent("demo", "2.0-1", "x86_64", "demo-2.0-1-x86_64.pkg.tar.zst");
    when(components.listByRepositoryId(1L)).thenReturn(List.of(live));
    when(database.build(any(), eq(false))).thenReturn(new byte[0]);

    service.stagedDatabase(runtime, new ArchPathParser().parse("core.db"),
        List.of(staged), null, false);

    org.mockito.ArgumentCaptor<List<com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord>>
        merged = org.mockito.ArgumentCaptor.forClass(List.class);
    verify(database).build(merged.capture(), eq(false));
    // One authoritative descriptor for the staged bytes: the shadowed live projection is gone.
    org.junit.jupiter.api.Assertions.assertEquals(1, merged.getValue().size());
    org.junit.jupiter.api.Assertions.assertEquals("2.0-1",
        merged.getValue().get(0).attributes().get("archVersion"));
  }

  @Test
  void stagedSignatureRequestsSignTheFilesDatabase() {
    when(components.listByRepositoryId(1L)).thenReturn(List.of());
    when(database.build(any(), eq(true))).thenReturn(new byte[0]);
    when(signing.active(runtime)).thenReturn(java.util.Optional.of(
        new ArchSigningService.SigningMaterial(
            1, "key", "fp", "public", "private", "passphrase")));
    when(signing.sign(any(), any(), any())).thenReturn(new byte[] {1});

    service.stagedDatabase(runtime, new ArchPathParser().parse("core.files.sig"),
        List.of(), null, false);

    verify(database).build(any(), eq(true));
  }

  @Test
  void groupDatabaseResolvesVersionsWithinEachMemberWithPacmanOrdering() {
    RepositoryRuntime member = new RepositoryRuntime(
        2L, "arch-member", RepositoryFormat.ARCH, RepositoryType.HOSTED, "arch-hosted", true,
        1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());
    RepositoryRuntime group = new RepositoryRuntime(
        3L, "arch-group", RepositoryFormat.ARCH, RepositoryType.GROUP, "arch-group", true,
        1L, null, null, null, true, null, null, null, null, null, List.of(member));
    when(components.listByRepositoryId(2L)).thenReturn(List.of(
        archComponent("demo", "1.0-1", "x86_64", "demo-1.0-1-x86_64.pkg.tar.zst"),
        archComponent("demo", "2.0-1", "x86_64", "demo-2.0-1-x86_64.pkg.tar.zst")));
    when(database.buildDescs(any(), eq(false))).thenReturn(new byte[0]);

    service.get(group, new ArchPathParser().parse("core.db"), false);

    org.mockito.ArgumentCaptor<List<com.github.klboke.kkrepo.protocol.arch.ArchDesc>> descs =
        org.mockito.ArgumentCaptor.forClass(List.class);
    verify(database).buildDescs(descs.capture(), eq(false));
    // The member's own two versions resolve with pacman ordering before the first-member
    // precedence applies, so the group advertises the current release.
    org.junit.jupiter.api.Assertions.assertEquals(1, descs.getValue().size());
    org.junit.jupiter.api.Assertions.assertEquals("2.0-1", descs.getValue().get(0).version());
  }

  @Test
  void groupDatabaseSelectsTheFinalReleaseAheadOfItsReleaseCandidate() {
    // Upstream finding (klboke review): grouping 1.0rc-1 and 1.0-1 of the same package used to
    // advertise only 1.0rc-1 because the comparator treated an exhausted token list as older even
    // when the other version carried a trailing alphabetic pre-release suffix.
    RepositoryRuntime member = new RepositoryRuntime(
        2L, "arch-member", RepositoryFormat.ARCH, RepositoryType.HOSTED, "arch-hosted", true,
        1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());
    RepositoryRuntime group = new RepositoryRuntime(
        3L, "arch-group", RepositoryFormat.ARCH, RepositoryType.GROUP, "arch-group", true,
        1L, null, null, null, true, null, null, null, null, null, List.of(member));
    when(components.listByRepositoryId(2L)).thenReturn(List.of(
        archComponent("demo", "1.0rc-1", "x86_64", "demo-1.0rc-1-x86_64.pkg.tar.zst"),
        archComponent("demo", "1.0-1", "x86_64", "demo-1.0-1-x86_64.pkg.tar.zst")));
    when(database.buildDescs(any(), eq(false))).thenReturn(new byte[0]);

    service.get(group, new ArchPathParser().parse("core.db"), false);

    org.mockito.ArgumentCaptor<List<com.github.klboke.kkrepo.protocol.arch.ArchDesc>> descs =
        org.mockito.ArgumentCaptor.forClass(List.class);
    verify(database).buildDescs(descs.capture(), eq(false));
    org.junit.jupiter.api.Assertions.assertEquals(1, descs.getValue().size());
    org.junit.jupiter.api.Assertions.assertEquals("1.0-1", descs.getValue().get(0).version());
  }

  @Test
  void rotatesKeysAndExposesTheirStatus() {
    ArchSigningKeyDao.SigningKey row = new ArchSigningKeyDao.SigningKey(
        1L, 2, "KEYID", "FINGERPRINT", "encrypted", "public", true, Instant.EPOCH);
    when(signing.rotate(runtime, "private", "passphrase")).thenReturn(row);
    ArchSigningService.KeyStatus rotated = service.rotateKey(runtime, "private", "passphrase");
    assertEquals(2, rotated.revision());
    assertEquals("KEYID", rotated.keyId());
    assertEquals("FINGERPRINT", rotated.fingerprint());

    when(signing.rotateGenerated(runtime)).thenReturn(row);
    assertEquals(2, service.rotateGeneratedKey(runtime).revision());

    when(signing.status(runtime)).thenReturn(rotated);
    assertEquals(rotated, service.keyStatus(runtime));
  }

  @Test
  void rejectsSigningOperationsOnProxyAndForeignRepositories() {
    RepositoryRuntime proxy = runtime(1L, RepositoryType.PROXY, true, "ALLOW", List.of());
    assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> service.rotateGeneratedKey(proxy));

    RepositoryRuntime foreign = new RepositoryRuntime(
        1L, "npm-hosted", RepositoryFormat.NPM, RepositoryType.HOSTED, "npm-hosted", true,
        1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());
    assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> service.keyStatus(foreign));
  }

  @Test
  void servesTheArmoredPublicKeyForGetAndHead() throws Exception {
    when(signing.publicKeyArmor(runtime)).thenReturn("armor");

    RepositoryResponse get = service.publicKey(runtime, false);
    assertEquals(200, get.status());
    assertEquals(ArchMediaTypes.PGP_KEYS, get.contentType());
    assertEquals("armor", new String(get.body().readAllBytes(),
        java.nio.charset.StandardCharsets.UTF_8));

    RepositoryResponse head = service.publicKey(runtime, true);
    assertEquals(200, head.status());
    assertFalse(head.hasBody());
    assertEquals(get.etag(), head.etag());
  }

  @Test
  void rejectsSignatureUploadsOutsideTheWritePolicy() {
    String fileName = "demo-1.0.0-1-x86_64.pkg.tar.zst.sig";
    assertThrows(RepositoryExceptions.BadRequestException.class,
        () -> service.publishSignature(runtime, "notes.txt",
            new ByteArrayInputStream(new byte[] {1}), "alice", "ip"));
    assertThrows(RepositoryExceptions.WritePolicyDenied.class,
        () -> service.publishSignature(
            runtime(1L, RepositoryType.HOSTED, true, "DENY", List.of()), fileName,
            new ByteArrayInputStream(new byte[] {1}), "alice", "ip"));

    RepositoryRuntime allowOnce =
        runtime(1L, RepositoryType.HOSTED, true, "ALLOW_ONCE", List.of());
    when(assets.find(allowOnce, fileName)).thenReturn(Optional.of(mock(AssetRecord.class)));
    assertThrows(RepositoryExceptions.WritePolicyDenied.class,
        () -> service.publishSignature(allowOnce, fileName,
            new ByteArrayInputStream(new byte[] {1}), "alice", "ip"));

    assertThrows(RepositoryExceptions.BadRequestException.class,
        () -> service.publishSignature(runtime, fileName,
            new ByteArrayInputStream(new byte[1024 * 1024]), "alice", "ip"));
    assertThrows(RepositoryExceptions.BadRequestException.class,
        () -> service.publishSignature(runtime, fileName, failingStream(), "alice", "ip"));
  }

  @Test
  void rejectsPackageUploadsOutsideTheWritePolicy() {
    String fileName = "demo-1.0.0-1-x86_64.pkg.tar.zst";
    assertThrows(RepositoryExceptions.WritePolicyDenied.class,
        () -> service.publish(runtime(1L, RepositoryType.HOSTED, true, "DENY", List.of()),
            fileName, new ByteArrayInputStream(new byte[] {1}), "alice", "ip"));

    RepositoryRuntime allowOnce =
        runtime(1L, RepositoryType.HOSTED, true, "ALLOW_ONCE", List.of());
    when(assets.find(allowOnce, fileName)).thenReturn(Optional.of(mock(AssetRecord.class)));
    assertThrows(RepositoryExceptions.WritePolicyDenied.class,
        () -> service.publish(allowOnce, fileName,
            new ByteArrayInputStream(new byte[] {1}), "alice", "ip"));

    assertThrows(RepositoryExceptions.BadRequestException.class,
        () -> service.publish(runtime, fileName, failingStream(), "alice", "ip"));
  }

  @Test
  void servesHostedPathsByKind() throws Exception {
    ArchPathParser parser = new ArchPathParser();
    assertEquals(200, service.get(runtime, parser.parse(""), false).status());
    assertEquals(200, service.get(runtime, parser.parse(""), true).status());

    when(components.listByRepositoryId(1L)).thenReturn(List.of());
    when(database.build(List.of(), false)).thenReturn(new byte[] {1, 2});
    RepositoryResponse databaseResponse = service.get(runtime, parser.parse("core.db"), false);
    assertEquals(200, databaseResponse.status());
    assertEquals(2, databaseResponse.contentLength());
    assertFalse(service.get(runtime, parser.parse("core.db"), true).hasBody());

    when(database.build(List.of(), true)).thenReturn(new byte[] {3});
    assertEquals(1, service.get(runtime, parser.parse("core.files"), false).contentLength());

    RepositoryResponse served = RepositoryResponse.noBody(200);
    when(assets.serve(runtime, "demo-1.0.0-1-x86_64.pkg.tar.zst", false)).thenReturn(served);
    assertSame(served, service.get(runtime,
        parser.parse("demo-1.0.0-1-x86_64.pkg.tar.zst"), false));
    when(assets.serve(runtime, "demo-1.0.0-1-x86_64.pkg.tar.zst.sig", false))
        .thenReturn(served);
    assertSame(served, service.get(runtime,
        parser.parse("demo-1.0.0-1-x86_64.pkg.tar.zst.sig"), false));

    when(signing.active(runtime)).thenReturn(Optional.of(material()));
    when(signing.sign(any(), any(), any())).thenReturn(new byte[] {9});
    assertEquals(200, service.get(runtime, parser.parse("core.db.sig"), false).status());

    when(signing.publicKeyArmor(runtime)).thenReturn("armor");
    assertEquals(200, service.get(runtime, parser.parse("public-key"), false).status());

    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> service.get(runtime, parser.parse("unknown.bin"), false));
    assertThrows(RepositoryExceptions.BadUpstreamException.class,
        () -> service.get(runtime(1L, RepositoryType.HOSTED, false, "ALLOW", List.of()),
            parser.parse(""), false));
  }

  @Test
  void servesProxyPaths() {
    RepositoryRuntime proxyRuntime =
        runtime(1L, RepositoryType.PROXY, true, "ALLOW", List.of());
    ArchPathParser parser = new ArchPathParser();
    assertEquals(200, service.get(proxyRuntime, parser.parse(""), false).status());
    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> service.get(proxyRuntime, parser.parse("unknown.bin"), false));

    RepositoryResponse upstream = RepositoryResponse.noBody(200);
    when(proxy.getAsset(proxyRuntime, "core.db", true)).thenReturn(upstream);
    assertSame(upstream, service.get(proxyRuntime, parser.parse("core.db"), true));
  }

  @Test
  void mergesGroupDatabasesAcrossHostedProxyAndNestedMembers() {
    RepositoryRuntime hostedMember =
        runtime(2L, RepositoryType.HOSTED, true, "ALLOW", List.of());
    RepositoryRuntime proxyMember = runtime(3L, RepositoryType.PROXY, true, null, List.of());
    RepositoryRuntime nestedGroup = runtime(5L, RepositoryType.GROUP, true, null, List.of());
    RepositoryRuntime cycleMember = runtime(4L, RepositoryType.GROUP, true, null, List.of());
    RepositoryRuntime group = runtime(4L, RepositoryType.GROUP, true, null,
        List.of(cycleMember, hostedMember, proxyMember, nestedGroup));
    ArchPathParser parser = new ArchPathParser();

    when(components.listByRepositoryId(2L)).thenReturn(List.of(
        archComponent("demo", "1.0-1", "x86_64", "demo-1.0-1-x86_64.pkg.tar.zst"),
        archComponent("demo", "2.0-1", "x86_64", "demo-2.0-1-x86_64.pkg.tar.zst")));
    RepositoryResponse upstream = RepositoryResponse.ok(
        new ByteArrayInputStream(new byte[] {1}), 1, "application/gzip", null, null);
    when(proxy.getAsset(proxyMember, "core.db", false)).thenReturn(upstream);
    when(database.parse(any(), eq("core.db"))).thenReturn(List.of(
        ArchDesc.parse(""), desc("other", "1.0-1", "x86_64")));
    when(database.buildDescs(any(), eq(false))).thenReturn(new byte[0]);

    assertEquals(200, service.get(group, parser.parse("core.db"), false).status());
    assertEquals(200, service.get(group, parser.parse(""), false).status());
    when(signing.publicKeyArmor(group)).thenReturn("armor");
    assertEquals(200, service.get(group, parser.parse("public-key"), false).status());
    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> service.get(group, parser.parse("unknown.bin"), false));

    ArgumentCaptor<List<ArchDesc>> descs = ArgumentCaptor.forClass(List.class);
    verify(database, org.mockito.Mockito.atLeastOnce()).buildDescs(descs.capture(), eq(false));
    assertEquals(2, descs.getValue().size());
  }

  @Test
  void resolvesFilesDatabaseAliasesAndMergedSignatures() {
    RepositoryRuntime hostedMember =
        runtime(2L, RepositoryType.HOSTED, true, "ALLOW", List.of());
    RepositoryRuntime group =
        runtime(4L, RepositoryType.GROUP, true, null, List.of(hostedMember));
    ArchPathParser parser = new ArchPathParser();
    when(components.listByRepositoryId(2L)).thenReturn(List.of());
    when(database.buildDescs(any(), anyBoolean())).thenReturn(new byte[0]);
    when(signing.active(group)).thenReturn(Optional.of(material()));
    when(signing.sign(any(), any(), any())).thenReturn(new byte[] {7});

    for (String name : List.of("core.files", "core.files.tar.gz", "core.files.tar.xz",
        "core.files.tar.zst")) {
      assertEquals(200, service.get(group, parser.parse(name), false).status());
    }
    assertEquals(200, service.get(group, parser.parse("core.files.sig"), false).status());
  }

  @Test
  void routesPackagesThroughNestedGroupMembers() {
    RepositoryRuntime hostedMember =
        runtime(2L, RepositoryType.HOSTED, true, "ALLOW", List.of());
    RepositoryRuntime nestedGroup =
        runtime(4L, RepositoryType.GROUP, true, null, List.of(hostedMember));
    RepositoryRuntime proxyMember = runtime(3L, RepositoryType.PROXY, true, null, List.of());
    RepositoryRuntime group = runtime(5L, RepositoryType.GROUP, true, null,
        List.of(proxyMember, nestedGroup));
    ArchPath path = new ArchPathParser().parse("demo-1.0.0-1-x86_64.pkg.tar.zst");
    when(proxy.getAsset(proxyMember, path.fileName(), false))
        .thenThrow(new RepositoryExceptions.NotFoundException(path.fileName()));
    RepositoryResponse served = RepositoryResponse.noBody(200);
    when(assets.serve(hostedMember, path.fileName(), false)).thenReturn(served);

    assertSame(served, service.get(group, path, false));
  }

  @Test
  void reportsUpstreamFailuresAndCyclesWhenRouting() {
    ArchPath path = new ArchPathParser().parse("demo-1.0.0-1-x86_64.pkg.tar.zst");
    RepositoryRuntime proxyMember = runtime(3L, RepositoryType.PROXY, true, null, List.of());
    RepositoryRuntime group = runtime(5L, RepositoryType.GROUP, true, null,
        List.of(proxyMember));
    when(proxy.getAsset(proxyMember, path.fileName(), false))
        .thenThrow(new RepositoryExceptions.BadUpstreamException("down"));
    assertThrows(RepositoryExceptions.BadUpstreamException.class,
        () -> service.get(group, path, false));

    RepositoryRuntime emptyGroup = runtime(6L, RepositoryType.GROUP, true, null, List.of());
    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> service.get(emptyGroup, path, false));

    RepositoryRuntime outerStub = runtime(7L, RepositoryType.GROUP, true, null, List.of());
    RepositoryRuntime inner =
        runtime(8L, RepositoryType.GROUP, true, null, List.of(outerStub));
    RepositoryRuntime outer = runtime(7L, RepositoryType.GROUP, true, null, List.of(inner));
    assertThrows(RepositoryExceptions.BadUpstreamException.class,
        () -> service.get(outer, path, false));
  }

  @Test
  void rejectsDeletesAndPublicationsOnInvalidTargets() {
    assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> service.delete(runtime, new ArchPathParser().parse("core.db"), true));

    RepositoryRuntime deny = runtime(1L, RepositoryType.HOSTED, true, "DENY", List.of());
    assertThrows(RepositoryExceptions.WritePolicyDenied.class,
        () -> service.delete(deny,
            new ArchPathParser().parse("demo-1.0.0-1-x86_64.pkg.tar.zst"), true));

    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> service.delete(runtime,
            new ArchPathParser().parse("demo-1.0.0-1-x86_64.pkg.tar.zst"), false));

    RepositoryRuntime group = runtime(1L, RepositoryType.GROUP, true, null, List.of());
    assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> service.publish(group, "demo-1.0.0-1-x86_64.pkg.tar.zst",
            new ByteArrayInputStream(new byte[] {1}), "alice", "ip"));

    RepositoryRuntime offline = runtime(1L, RepositoryType.HOSTED, false, "ALLOW", List.of());
    assertThrows(RepositoryExceptions.BadUpstreamException.class,
        () -> service.publish(offline, "demo-1.0.0-1-x86_64.pkg.tar.zst",
            new ByteArrayInputStream(new byte[] {1}), "alice", "ip"));
  }

  @Test
  void stagedDatabaseAppliesDeletionsAndRequiresAnActiveSigningKey() {
    com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord live =
        archComponent("demo", "1.0-1", "x86_64", "demo-1.0-1-x86_64.pkg.tar.zst");
    com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord kept =
        archComponent("other", "1.0-1", "x86_64", "other-1.0-1-x86_64.pkg.tar.zst");
    when(components.listByRepositoryId(1L)).thenReturn(List.of(live, kept));
    when(database.build(any(), eq(false))).thenReturn(new byte[0]);

    service.stagedDatabase(runtime, new ArchPathParser().parse("core.db"), List.of(),
        Set.of("demo-1.0-1-x86_64.pkg.tar.zst"), false);

    ArgumentCaptor<List<com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord>>
        merged = ArgumentCaptor.forClass(List.class);
    verify(database).build(merged.capture(), eq(false));
    assertEquals(1, merged.getValue().size());
    assertEquals("other", merged.getValue().getFirst().name());

    when(signing.active(runtime)).thenReturn(Optional.empty());
    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> service.get(runtime, new ArchPathParser().parse("core.db.sig"), false));
  }

  private static ArchSigningService.SigningMaterial material() {
    return new ArchSigningService.SigningMaterial(
        1, "key", "fp", "public", "private", "passphrase");
  }

  private static InputStream failingStream() {
    return new InputStream() {
      @Override
      public int read() throws IOException {
        throw new IOException("boom");
      }
    };
  }

  private static RepositoryRuntime runtime(
      long id, RepositoryType type, boolean online, String writePolicy,
      List<RepositoryRuntime> members) {
    return new RepositoryRuntime(
        id, "arch-" + type.name().toLowerCase(), RepositoryFormat.ARCH, type, "arch",
        online, 1L, writePolicy, null, null, true, null, null, null, null, null, members);
  }

  private RepositoryRuntime allowOnceRuntime() {
    return new RepositoryRuntime(
        1L, "arch-hosted", RepositoryFormat.ARCH, RepositoryType.HOSTED, "arch-hosted", true,
        1L, "ALLOW_ONCE", null, null, true, null, null, null, null, null, List.of());
  }

  private static com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord
      archComponent(String name, String version, String architecture, String fileName) {
    java.util.Map<String, Object> attributes = new java.util.LinkedHashMap<>();
    attributes.put("archFileName", fileName);
    attributes.put("archName", name);
    attributes.put("archVersion", version);
    attributes.put("archArchitecture", architecture);
    return new com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord(
        null, 1L, RepositoryFormat.ARCH, null, name, version + "@" + architecture,
        "arch-package", new byte[32], attributes, java.time.Instant.now());
  }

  @Test
  void deletingAPackageRemovesItsSignature() {
    String fileName = "demo-1.0.0-1-x86_64.pkg.tar.zst";
    when(assets.find(runtime, fileName)).thenReturn(Optional.of(mock(AssetRecord.class)));

    service.delete(runtime, new ArchPathParser().parse(fileName), true);

    verify(assets).delete(runtime, fileName);
    verify(assets).delete(runtime, fileName + ".sig");
  }

  private static ArchDesc desc(String fileName) {
    return new ArchDesc(
        fileName, "demo", "demo", "1.0.0-1", "Demo", 1L, 2L, "md5", "sha256", null, null,
        List.of("MIT"), "x86_64", 1L, "packager", List.of(), List.of(), List.of(), List.of(),
        List.of(), List.of(), List.of(), List.of());
  }

  private static ArchDesc desc(String name, String version, String architecture) {
    return new ArchDesc(
        name + "-" + version + "-" + architecture + ".pkg.tar.zst", name, name, version,
        "Demo", 1L, 2L, "md5", "sha256", null, null, List.of("MIT"), architecture, 1L,
        "packager", List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
        List.of(), List.of());
  }
}
