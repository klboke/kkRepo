package com.github.klboke.kkrepo.server.yum;

import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryIndexRebuildDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.protocol.yum.RpmCoordinate;
import com.github.klboke.kkrepo.protocol.yum.RpmDependency;
import com.github.klboke.kkrepo.protocol.yum.RpmFile;
import com.github.klboke.kkrepo.protocol.yum.RpmMetadata;
import com.github.klboke.kkrepo.protocol.yum.RpmMetadataParser;
import com.github.klboke.kkrepo.protocol.yum.YumMetadataDepth;
import com.github.klboke.kkrepo.protocol.yum.YumPaths;
import com.github.klboke.kkrepo.server.blob.BlobReferenceCodec;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.proxy.RemoteUrlBuilder;
import com.github.klboke.kkrepo.server.raw.RawGroupService;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.raw.RawProxyService;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPOutputStream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class YumService {
  private static final int MAX_COMPONENT_NAME_LENGTH = 512;
  private static final int MAX_COMPONENT_VERSION_LENGTH = 255;
  private static final String RPM_CONTENT_TYPE = "application/x-rpm";
  private static final String XML_CONTENT_TYPE = "application/xml";
  private static final String GZIP_CONTENT_TYPE = "application/x-gzip";

  private final RawHostedService hosted;
  private final RawProxyService proxy;
  private final RawGroupService group;
  private final AssetDao assetDao;
  private final BlobStorageRegistry blobStorageRegistry;
  private final RepositoryIndexRebuildDao indexRebuildDao;

  private YumSigningService signing;

  @Autowired
  void setSigning(YumSigningService signing) {
    this.signing = signing;
  }

  public YumService(
      RawHostedService hosted,
      RawProxyService proxy,
      RawGroupService group,
      AssetDao assetDao,
      BlobStorageRegistry blobStorageRegistry,
      RepositoryIndexRebuildDao indexRebuildDao) {
    this.hosted = hosted;
    this.proxy = proxy;
    this.group = group;
    this.assetDao = assetDao;
    this.blobStorageRegistry = blobStorageRegistry;
    this.indexRebuildDao = indexRebuildDao;
  }

  public RepositoryResponse get(RepositoryRuntime runtime, String rawPath, boolean headOnly) {
    String path = normalize(rawPath);
    if (path.isEmpty()) {
      return repositoryInfo(headOnly);
    }
    if (signing != null && !runtime.isHosted() && path.endsWith("repodata/repomd.xml.asc")) {
      String root = YumMetadataDepth.metadataRoot(path);
      if (root != null && path.equals(root + "repodata/repomd.xml.asc")) {
        var signature = signing.signature(runtime.id(), headOnly,
            () -> get(runtime, root + "repodata/repomd.xml", false));
        if (signature.isPresent()) return signature.get();
      }
    }
    if (runtime.type() == RepositoryType.GROUP && YumMetadataDepth.metadataRoot(path) != null
        && canAggregateGroupMetadata(runtime)) {
      return groupMetadata(runtime, path, headOnly);
    }
    return dispatchRawGet(runtime, path, headOnly);
  }

  public RepositoryResponse put(
      RepositoryRuntime runtime,
      String rawPath,
      InputStream body,
      String contentType,
      String createdBy,
      String createdByIp) {
    ensureHosted(runtime);
    String path = normalize(rawPath);
    boolean rpm = YumPaths.isRpm(path);
    RepositoryResponse response;
    if (rpm) {
      if (YumMetadataDepth.root(path, runtime.yumRepodataDepth()) == null) {
        throw new RepositoryExceptions.BadRequestException("RPM path is above the configured Yum repodata depth");
      }
      response = hosted.putWithComponent(runtime, path, body,
          blankToDefault(contentType, contentType(path)), createdBy, createdByIp,
          file -> rpmComponent(runtime, path, file));
    } else {
      if ("STRICT".equals(runtime.layoutPolicy()) && !YumPaths.isComps(path)) {
        throw new RepositoryExceptions.LayoutPolicyViolation("Invalid path for a Yum repository: " + path);
      }
      response = hosted.put(runtime, path, body,
          blankToDefault(contentType, contentType(path)), createdBy, createdByIp);
    }
    if (rpm || YumMetadataDepth.metadataRoot(path) != null) {
      enqueueMetadataRebuild(runtime, path);
    }
    return normalizeHostedPutResponse(response);
  }

  private static RepositoryResponse normalizeHostedPutResponse(RepositoryResponse response) {
    return response.status() == 201 ? response.withStatus(200) : response;
  }

  private static RawHostedService.ComponentMetadata rpmComponent(
      RepositoryRuntime runtime, String path, Path file) throws IOException {
    RpmMetadata rpm;
    try {
      rpm = RpmMetadataParser.parse(file);
    } catch (IllegalArgumentException e) {
      throw new RepositoryExceptions.LayoutPolicyViolation("Invalid RPM package: " + path);
    }
    // Nexus groups architectures under one name and version-release. Epoch stays in repodata.
    String version = rpm.version() + "-" + rpm.release();
    if (rpm.name().length() > MAX_COMPONENT_NAME_LENGTH || version.length() > MAX_COMPONENT_VERSION_LENGTH) {
      throw new RepositoryExceptions.LayoutPolicyViolation("RPM name or version too long: " + path);
    }
    ComponentRecord component = new ComponentRecord(null, runtime.id(), runtime.format(),
        null, rpm.name(), version, runtime.format().id(),
        PersistenceHashes.componentCoordinateHash(null, rpm.name(), version), Map.of(), Instant.now());
    return new RawHostedService.ComponentMetadata(component, rpm.toAttributes());
  }

  public RepositoryResponse delete(RepositoryRuntime runtime, String rawPath) {
    ensureHosted(runtime);
    String path = normalize(rawPath);
    RepositoryResponse response = hosted.delete(runtime, path);
    if (response.status() == 204 && (YumPaths.isRpm(path) || YumMetadataDepth.metadataRoot(path) != null)) {
      enqueueMetadataRebuild(runtime, path);
    }
    return response;
  }

  private RepositoryResponse dispatchRawGet(RepositoryRuntime runtime, String rawPath, boolean headOnly) {
    // .rpm bodies remain on RawAssetReader, which enforces ArtifactDownloadPolicy before blob IO.
    return switch (runtime.type()) {
      case HOSTED -> hosted.get(runtime, rawPath, headOnly);
      // Compressed indexes can be large. Apply the metadata age but keep the content timeout.
      case PROXY -> YumMetadataDepth.metadataRoot(rawPath) != null
          ? proxy.getPinnedAssetFromUrl(runtime, rawPath,
              RemoteUrlBuilder.repositoryPathString(runtime.proxyRemoteUrl(), rawPath), headOnly)
          : proxy.get(runtime, rawPath, headOnly);
      case GROUP -> group.getFromMembers(runtime, rawPath,
          member -> dispatchRawGet(member, rawPath, headOnly));
    };
  }

  private static boolean canAggregateGroupMetadata(RepositoryRuntime runtime) {
    for (RepositoryRuntime member : runtime.members()) {
      if (member.type() == RepositoryType.PROXY) return false;
      if (member.type() == RepositoryType.GROUP && !canAggregateGroupMetadata(member)) return false;
    }
    return true;
  }

  private void enqueueMetadataRebuild(RepositoryRuntime runtime, String path) {
    if (indexRebuildDao != null) {
      indexRebuildDao.enqueue(runtime.id(), RepositoryIndexRebuildDao.YUM_METADATA,
          YumMetadataDepth.rebuildScope(runtime.yumRepodataDepth(), path));
    }
  }

  public void rebuildMetadata(RepositoryRuntime runtime, String createdBy, String createdByIp) {
    List<AssetRecord> records = assetDao.listAssetsByPrefix(runtime.id(), "");
    Map<String, List<RpmAsset>> roots = new LinkedHashMap<>();
    if (runtime.yumRepodataDepth() == 0) roots.put("", new ArrayList<>());
    // Keep known roots after deleting their last RPM or changing depth. Obsolete roots receive
    // empty indexes instead of continuing to advertise packages at an outdated base URL.
    for (AssetRecord record : records) {
      String root = YumMetadataDepth.metadataRoot(record.path());
      if (root != null && record.path().equals(root + "repodata/repomd.xml")) {
        roots.computeIfAbsent(root, ignored -> new ArrayList<>());
      }
    }
    for (RpmAsset rpm : rpmAssets(records)) {
      String root = YumMetadataDepth.root(rpm.path(), runtime.yumRepodataDepth());
      if (root != null) roots.computeIfAbsent(root, ignored -> new ArrayList<>()).add(relative(rpm, root));
    }
    roots.forEach((root, rpms) -> writeMetadata(runtime, root, rpms, createdBy, createdByIp));
  }

  public void rebuildMetadata(RepositoryRuntime runtime, String scope, String createdBy, String createdByIp) {
    String root = YumMetadataDepth.scopedRoot(runtime.yumRepodataDepth(), scope);
    if (root == null) {
      // Legacy/full markers, or mutations queued using a pre-configuration runtime snapshot.
      rebuildMetadata(runtime, createdBy, createdByIp);
      return;
    }
    List<RpmAsset> rpms = rpmAssetsInRoot(runtime, root).stream()
        .map(rpm -> relative(rpm, root)).toList();
    // Even the last deletion must publish an empty index at this root.
    writeMetadata(runtime, root, rpms, createdBy, createdByIp);
  }

  private void writeMetadata(RepositoryRuntime runtime, String root, List<RpmAsset> rpms,
      String createdBy, String createdByIp) {
    MetadataFile primary = gzipMetadata(primaryXml(rpms));
    MetadataFile filelists = gzipMetadata(filelistsXml(rpms));
    MetadataFile other = gzipMetadata(otherXml(rpms));
    String repomd = repomdXml(List.of(
        new RepomdEntry("primary", "repodata/" + primary.fileName(), primary),
        new RepomdEntry("filelists", "repodata/" + filelists.fileName(), filelists),
        new RepomdEntry("other", "repodata/" + other.fileName(), other)));
    hosted.putGenerated(runtime, root + "repodata/" + primary.fileName(),
        new ByteArrayInputStream(primary.bytes()), GZIP_CONTENT_TYPE, createdBy, createdByIp);
    hosted.putGenerated(runtime, root + "repodata/" + filelists.fileName(),
        new ByteArrayInputStream(filelists.bytes()), GZIP_CONTENT_TYPE, createdBy, createdByIp);
    hosted.putGenerated(runtime, root + "repodata/" + other.fileName(),
        new ByteArrayInputStream(other.bytes()), GZIP_CONTENT_TYPE, createdBy, createdByIp);
    hosted.putGenerated(runtime, root + "repodata/repomd.xml",
        new ByteArrayInputStream(repomd.getBytes(StandardCharsets.UTF_8)),
        XML_CONTENT_TYPE, createdBy, createdByIp);
  }

  private RepositoryResponse groupMetadata(RepositoryRuntime runtime, String path, boolean headOnly) {
    String root = YumMetadataDepth.metadataRoot(path);
    List<RpmAsset> rpms = groupRpmAssets(runtime, root);
    path = path.substring(root.length());
    MetadataFile primary = gzipMetadata(primaryXml(rpms));
    MetadataFile filelists = gzipMetadata(filelistsXml(rpms));
    MetadataFile other = gzipMetadata(otherXml(rpms));
    List<RepomdEntry> entries = List.of(
        new RepomdEntry("primary", "repodata/" + primary.fileName(), primary),
        new RepomdEntry("filelists", "repodata/" + filelists.fileName(), filelists),
        new RepomdEntry("other", "repodata/" + other.fileName(), other));
    if ("repodata/repomd.xml".equals(path)) {
      // The client fetches the XML and its detached signature in separate requests, possibly
      // from different replicas. Identical group contents must produce identical XML bytes.
      long timestamp = rpms.stream().mapToLong(RpmAsset::unixTime).max().orElse(0);
      byte[] bytes = repomdXml(entries, timestamp).getBytes(StandardCharsets.UTF_8);
      return bytes(bytes, XML_CONTENT_TYPE, headOnly);
    }
    for (RepomdEntry entry : entries) {
      if (entry.href().equals(path)) {
        return bytes(entry.file().bytes(), GZIP_CONTENT_TYPE, headOnly);
      }
    }
    throw new RepositoryExceptions.NotFoundException(path);
  }

  private List<RpmAsset> groupRpmAssets(RepositoryRuntime runtime, String root) {
    if (runtime.type() == RepositoryType.GROUP) {
      List<RpmAsset> assets = new ArrayList<>();
      for (RepositoryRuntime member : runtime.members()) {
        if (member.type() == RepositoryType.PROXY) continue;
        assets.addAll(groupRpmAssets(member, root));
      }
      assets.sort(Comparator.comparing(RpmAsset::path));
      return assets;
    }
    if (!root.equals(YumMetadataDepth.root(root + "package.rpm", runtime.yumRepodataDepth()))) {
      return List.of();
    }
    return rpmAssetsInRoot(runtime, root).stream()
        .filter(rpm -> root.equals(YumMetadataDepth.root(rpm.path(), runtime.yumRepodataDepth())))
        .map(rpm -> relative(rpm, root)).toList();
  }

  private List<RpmAsset> rpmAssetsInRoot(RepositoryRuntime runtime, String root) {
    // MySQL LIKE may also return case/accent-equivalent paths; preserve exact URL identity before
    // loading blob attributes or publishing an index for this root.
    return rpmAssets(assetDao.listAssetsByPrefix(runtime.id(), root).stream()
        .filter(asset -> asset.path().startsWith(root)).toList());
  }

  private static RpmAsset relative(RpmAsset rpm, String root) {
    return new RpmAsset(rpm.path().substring(root.length()), rpm.metadata(), rpm.sha256(),
        rpm.size(), rpm.lastUpdated());
  }

  private List<RpmAsset> rpmAssets(List<AssetRecord> records) {
    List<RpmAsset> assets = new ArrayList<>();
    Map<Long, AssetBlobRecord> blobs = blobsByAssetId(records);
    for (AssetRecord asset : records) {
      if (!YumPaths.isRpm(asset.path()) || asset.assetBlobId() == null) continue;
      AssetBlobRecord blob = blobs.get(asset.assetBlobId());
      if (blob == null) continue;
      RpmCoordinate coordinate = rpmCoordinate(asset.path());
      Instant lastUpdated = asset.lastUpdatedAt() == null ? Instant.EPOCH : asset.lastUpdatedAt();
      RpmMetadata metadata = rpmMetadata(blob, coordinate, lastUpdated);
      assets.add(new RpmAsset(asset.path(), metadata, blob.sha256(), blob.size(), lastUpdated));
    }
    assets.sort(Comparator.comparing(RpmAsset::path));
    return assets;
  }

  private Map<Long, AssetBlobRecord> blobsByAssetId(List<AssetRecord> assets) {
    List<Long> blobIds = assets.stream()
        .filter(asset -> YumPaths.isRpm(asset.path()))
        .map(AssetRecord::assetBlobId)
        .filter(id -> id != null)
        .toList();
    return assetDao.findBlobsByIds(blobIds);
  }

  private RpmMetadata rpmMetadata(AssetBlobRecord blob, RpmCoordinate coordinate, Instant lastUpdated) {
    RpmMetadata metadata = RpmMetadata.fromAttributes(blob.attributes());
    if (metadata != null) {
      return metadata;
    }
    RpmMetadata parsed = parseBlobMetadata(blob);
    if (parsed != null) {
      Map<String, Object> attrs = new LinkedHashMap<>(blob.attributes());
      attrs.putAll(parsed.toAttributes());
      assetDao.updateBlobAttributes(blob.id(), attrs);
      return parsed;
    }
    return RpmMetadata.fallback(coordinate, lastUpdated);
  }

  private RpmMetadata parseBlobMetadata(AssetBlobRecord blob) {
    if (blobStorageRegistry == null || blob == null) {
      return null;
    }
    try {
      BlobStorage storage = blobStorageRegistry.forBlobStoreId(blob.blobStoreId());
      BlobReference reference = BlobReferenceCodec.reference(
          blob.blobRef(), blob.objectKey(), blob.sha256(), blob.size());
      try (InputStream input = storage.getRange(reference, 0, RpmMetadataParser.defaultRangeReadBytes())
          .orElse(null)) {
        if (input == null) {
          return null;
        }
        return RpmMetadataParser.parse(input);
      }
    } catch (RuntimeException | IOException e) {
      return null;
    }
  }

  static String primaryXml(List<RpmAsset> rpms) {
    StringBuilder xml = new StringBuilder();
    xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
    xml.append("<metadata xmlns=\"http://linux.duke.edu/metadata/common\" packages=\"")
        .append(rpms.size()).append("\">\n");
    for (RpmAsset rpm : rpms) {
      xml.append("  <package type=\"rpm\">\n");
      RpmMetadata meta = rpm.metadata();
      xml.append("    <name>").append(escape(meta.name())).append("</name>\n");
      xml.append("    <arch>").append(escape(meta.arch())).append("</arch>\n");
      appendVersion(xml, meta);
      xml.append("    <checksum type=\"sha256\" pkgid=\"YES\">").append(rpm.sha256()).append("</checksum>\n");
      xml.append("    <summary>").append(escape(defaultString(meta.summary(), meta.name()))).append("</summary>\n");
      xml.append("    <description>").append(escape(defaultString(meta.description(), meta.summary()))).append("</description>\n");
      xml.append("    <packager>").append(escape(defaultString(meta.packager(), "kkrepo"))).append("</packager>\n");
      xml.append("    <url>").append(escape(meta.url())).append("</url>\n");
      xml.append("    <time file=\"").append(rpm.unixTime()).append("\" build=\"")
          .append(meta.buildTime() > 0 ? meta.buildTime() : rpm.unixTime()).append("\"/>\n");
      xml.append("    <size package=\"").append(rpm.size()).append("\" installed=\"")
          .append(meta.installedSize()).append("\" archive=\"").append(meta.archiveSize()).append("\"/>\n");
      xml.append("    <location href=\"").append(escapeAttr(rpm.path())).append("\"/>\n");
      xml.append("    <format xmlns:rpm=\"http://linux.duke.edu/metadata/rpm\">\n");
      xml.append("      <rpm:license>").append(escape(meta.license())).append("</rpm:license>\n");
      xml.append("      <rpm:vendor>").append(escape(meta.vendor())).append("</rpm:vendor>\n");
      xml.append("      <rpm:group>").append(escape(defaultString(meta.group(), "Unspecified"))).append("</rpm:group>\n");
      xml.append("      <rpm:buildhost>").append(escape(meta.buildHost())).append("</rpm:buildhost>\n");
      xml.append("      <rpm:sourcerpm>").append(escape(meta.sourceRpm())).append("</rpm:sourcerpm>\n");
      xml.append("      <rpm:header-range start=\"").append(meta.headerStart()).append("\" end=\"")
          .append(meta.headerEnd()).append("\"/>\n");
      appendDependencies(xml, "rpm:provides", meta.provides());
      appendDependencies(xml, "rpm:conflicts", meta.conflicts());
      appendDependencies(xml, "rpm:obsoletes", meta.obsoletes());
      appendDependencies(xml, "rpm:requires", meta.requires());
      appendFiles(xml, meta.files(), true);
      xml.append("    </format>\n");
      xml.append("  </package>\n");
    }
    xml.append("</metadata>\n");
    return xml.toString();
  }

  static String filelistsXml(List<RpmAsset> rpms) {
    StringBuilder xml = new StringBuilder();
    xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
    xml.append("<filelists xmlns=\"http://linux.duke.edu/metadata/filelists\" packages=\"")
        .append(rpms.size()).append("\">\n");
    for (RpmAsset rpm : rpms) {
      xml.append("  <package pkgid=\"").append(rpm.sha256()).append("\" name=\"")
          .append(escapeAttr(rpm.metadata().name())).append("\" arch=\"")
          .append(escapeAttr(rpm.metadata().arch())).append("\">\n");
      appendVersion(xml, rpm.metadata());
      appendFiles(xml, rpm.metadata().files(), false);
      xml.append("  </package>\n");
    }
    xml.append("</filelists>\n");
    return xml.toString();
  }

  static String otherXml(List<RpmAsset> rpms) {
    StringBuilder xml = new StringBuilder();
    xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
    xml.append("<otherdata xmlns=\"http://linux.duke.edu/metadata/other\" packages=\"")
        .append(rpms.size()).append("\">\n");
    for (RpmAsset rpm : rpms) {
      xml.append("  <package pkgid=\"").append(rpm.sha256()).append("\" name=\"")
          .append(escapeAttr(rpm.metadata().name())).append("\" arch=\"")
          .append(escapeAttr(rpm.metadata().arch())).append("\">\n");
      appendVersion(xml, rpm.metadata());
      xml.append("  </package>\n");
    }
    xml.append("</otherdata>\n");
    return xml.toString();
  }

  static String repomdXml(List<RepomdEntry> entries) {
    return repomdXml(entries, Instant.now().getEpochSecond());
  }

  private static String repomdXml(List<RepomdEntry> entries, long now) {
    StringBuilder xml = new StringBuilder();
    xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
    xml.append("<repomd xmlns=\"http://linux.duke.edu/metadata/repo\">\n");
    for (RepomdEntry entry : entries) {
      MetadataFile file = entry.file();
      xml.append("  <data type=\"").append(entry.type()).append("\">\n");
      xml.append("    <checksum type=\"sha256\">").append(file.sha256()).append("</checksum>\n");
      xml.append("    <open-checksum type=\"sha256\">").append(file.openSha256()).append("</open-checksum>\n");
      xml.append("    <location href=\"").append(entry.href()).append("\"/>\n");
      xml.append("    <timestamp>").append(now).append("</timestamp>\n");
      xml.append("    <size>").append(file.bytes().length).append("</size>\n");
      xml.append("    <open-size>").append(file.openSize()).append("</open-size>\n");
      xml.append("  </data>\n");
    }
    xml.append("</repomd>\n");
    return xml.toString();
  }

  static MetadataFile gzipMetadata(String xml) {
    byte[] open = xml.getBytes(StandardCharsets.UTF_8);
    byte[] gz;
    try {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
        gzip.write(open);
      }
      gz = out.toByteArray();
    } catch (Exception e) {
      throw new IllegalStateException("Failed to gzip Yum metadata", e);
    }
    return new MetadataFile(sha256(gz) + "-" + kindName(xml) + ".xml.gz",
        gz, sha256(gz), sha256(open), open.length);
  }

  private RepositoryResponse repositoryInfo(boolean headOnly) {
    String body = """
        <!DOCTYPE html>
        <html><body>
        <a href="repodata/repomd.xml">repodata/repomd.xml</a>
        </body></html>
        """;
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    return RepositoryResponse.bytes(200, bytes, "text/html", null, null, headOnly);
  }

  private static RepositoryResponse bytes(byte[] bytes, String contentType, boolean headOnly) {
    return RepositoryResponse.bytes(200, bytes, contentType, null, null, headOnly);
  }

  private static String kindName(String xml) {
    if (xml.contains("<metadata ")) return "primary";
    if (xml.contains("<filelists ")) return "filelists";
    return "other";
  }

  static RpmCoordinate rpmCoordinate(String path) {
    String file = path.substring(path.lastIndexOf('/') + 1);
    if (YumPaths.isRpm(file)) file = file.substring(0, file.lastIndexOf('.'));
    int archSep = file.lastIndexOf('.');
    String arch = archSep > 0 && archSep < file.length() - 1 ? file.substring(archSep + 1) : "noarch";
    String nameVersionRelease = archSep > 0 ? file.substring(0, archSep) : file;
    int releaseSep = nameVersionRelease.lastIndexOf('-');
    int versionSep = releaseSep <= 0 ? -1 : nameVersionRelease.lastIndexOf('-', releaseSep - 1);
    if (versionSep <= 0 || releaseSep <= versionSep) {
      return new RpmCoordinate(file, "0", "0", arch);
    }
    return new RpmCoordinate(
        nameVersionRelease.substring(0, versionSep),
        nameVersionRelease.substring(versionSep + 1, releaseSep),
        nameVersionRelease.substring(releaseSep + 1),
        arch);
  }

  private static String contentType(String path) {
    String lower = path.toLowerCase(Locale.ROOT);
    if (YumPaths.isRpm(path)) return RPM_CONTENT_TYPE;
    if (lower.endsWith(".xml")) return XML_CONTENT_TYPE;
    if (lower.endsWith(".gz")) return GZIP_CONTENT_TYPE;
    return "application/octet-stream";
  }

  private static String normalize(String rawPath) {
    String path = rawPath == null ? "" : rawPath.trim().replaceAll("/+", "/");
    while (path.startsWith("/")) path = path.substring(1);
    while (path.endsWith("/") && path.length() > 1) path = path.substring(0, path.length() - 1);
    return path;
  }

  private static String blankToDefault(String value, String fallback) {
    return value == null || value.isBlank() ? fallback : value;
  }

  private static String defaultString(String value, String fallback) {
    return value == null || value.isBlank() ? fallback : value;
  }

  private static void appendVersion(StringBuilder xml, RpmMetadata meta) {
    xml.append("    <version epoch=\"").append(escapeAttr(defaultString(meta.epoch(), "0")))
        .append("\" ver=\"").append(escapeAttr(meta.version()))
        .append("\" rel=\"").append(escapeAttr(meta.release())).append("\"/>\n");
  }

  private static void appendDependencies(StringBuilder xml, String element, List<RpmDependency> dependencies) {
    if (dependencies == null || dependencies.isEmpty()) {
      return;
    }
    xml.append("      <").append(element).append(">\n");
    for (RpmDependency dependency : dependencies) {
      if (dependency.name() == null || dependency.name().isBlank()) continue;
      xml.append("        <rpm:entry name=\"").append(escapeAttr(dependency.name())).append("\"");
      if (dependency.flags() != null && !dependency.flags().isBlank()) {
        xml.append(" flags=\"").append(escapeAttr(dependency.flags())).append("\"");
        if (dependency.epoch() != null && !dependency.epoch().isBlank()) {
          xml.append(" epoch=\"").append(escapeAttr(dependency.epoch())).append("\"");
        }
        if (dependency.version() != null && !dependency.version().isBlank()) {
          xml.append(" ver=\"").append(escapeAttr(dependency.version())).append("\"");
        }
        if (dependency.release() != null && !dependency.release().isBlank()) {
          xml.append(" rel=\"").append(escapeAttr(dependency.release())).append("\"");
        }
      }
      if (dependency.pre()) {
        xml.append(" pre=\"1\"");
      }
      xml.append("/>\n");
    }
    xml.append("      </").append(element).append(">\n");
  }

  private static void appendFiles(StringBuilder xml, List<RpmFile> files, boolean primaryOnly) {
    if (files == null || files.isEmpty()) {
      return;
    }
    for (RpmFile file : files) {
      if (file.path() == null || file.path().isBlank()) continue;
      if (primaryOnly && !RpmMetadataParser.isPrimaryFile(file.path())) continue;
      xml.append(primaryOnly ? "      " : "    ");
      xml.append("<file");
      if (file.type() != null && !file.type().isBlank() && !"file".equals(file.type())) {
        xml.append(" type=\"").append(escapeAttr(file.type())).append("\"");
      }
      xml.append(">").append(escape(file.path())).append("</file>\n");
    }
  }

  private static String escape(String value) {
    if (value == null) return "";
    return value.replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;");
  }

  private static String escapeAttr(String value) {
    return escape(value).replace("\"", "&quot;");
  }

  static String sha256(byte[] bytes) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("Missing SHA-256", e);
    }
  }

  private static void ensureHosted(RepositoryRuntime runtime) {
    if (runtime.type() != RepositoryType.HOSTED) {
      throw new RepositoryExceptions.MethodNotAllowed("Operation is only valid on hosted Yum repositories");
    }
  }

  record RpmAsset(
      String path,
      RpmMetadata metadata,
      String sha256,
      long size,
      Instant lastUpdated) {
    long unixTime() {
      return lastUpdated.getEpochSecond();
    }
  }

  record MetadataFile(
      String fileName,
      byte[] bytes,
      String sha256,
      String openSha256,
      long openSize) {
  }

  record RepomdEntry(String type, String href, MetadataFile file) {
  }
}
