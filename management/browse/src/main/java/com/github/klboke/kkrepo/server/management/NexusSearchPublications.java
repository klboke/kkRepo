package com.github.klboke.kkrepo.server.management;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AnsibleGalaxyRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.AnsibleGalaxyRegistryDao.ArtifactRef;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.TerraformRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.TerraformRegistryDao.PublishedPlatform;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.protocol.ansible.AnsibleGalaxyPathParser;
import com.github.klboke.kkrepo.protocol.terraform.TerraformPath;
import com.github.klboke.kkrepo.server.catalog.BrowseAssetVisibility;
import com.github.klboke.kkrepo.server.management.NexusComponentSearchBackend.Candidate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** Resolves files which Browse presents under a different path from their stored asset. */
@Component
class NexusSearchPublications {
  private final AnsibleGalaxyRegistryDao galaxy;
  private final TerraformRegistryDao terraform;

  NexusSearchPublications(AnsibleGalaxyRegistryDao galaxy, TerraformRegistryDao terraform) {
    this.galaxy = galaxy;
    this.terraform = terraform;
  }

  /** Read shared publication state once per format for this batch only. */
  Page load(List<Candidate> candidates) {
    List<Long> collections = new ArrayList<>();
    List<Long> providers = new ArrayList<>();
    for (Candidate candidate : candidates) {
      if (candidate.repository().format() == RepositoryFormat.ANSIBLEGALAXY) {
        collections.add(candidate.component().id());
      } else if (hostedProvider(candidate)) {
        providers.add(candidate.component().id());
      }
    }
    return new Page(
        collections.isEmpty() ? Map.of() : galaxy.publishedArtifacts(collections),
        providers.isEmpty() ? Map.of() : terraform.publishedPlatforms(providers).stream()
            .collect(Collectors.groupingBy(PublishedPlatform::componentId)));
  }

  private static boolean hostedProvider(Candidate candidate) {
    return candidate.repository().format() == RepositoryFormat.TERRAFORM
        && candidate.repository().type() == RepositoryType.HOSTED
        && "terraform-provider".equals(candidate.component().kind());
  }

  record Page(Map<Long, ArtifactRef> collections, Map<Long, List<PublishedPlatform>> providers) {
    /** Keep the stored asset id for pagination and return only a browsable, downloadable path. */
    AssetRecord visible(Candidate owner, AssetRecord asset, Predicate<String> canBrowse) {
      var repository = owner.repository();
      var component = owner.component();
      if (asset.repositoryId() != repository.id() || asset.format() != repository.format()
          || !component.id().equals(asset.componentId())
          || BrowseAssetVisibility.hidden(repository.format(), component.name())) {
        return null;
      }
      if (asset.format() == RepositoryFormat.ANSIBLEGALAXY) {
        ArtifactRef artifact = collections.get(component.id());
        return artifact != null && artifact.repositoryId() == asset.repositoryId()
            && artifact.artifactAssetId() == asset.id()
            && (AnsibleGalaxyPathParser.ARTIFACT_BASE + artifact.artifactFilename()).equals(asset.path())
            && canBrowse.test(asset.path()) ? asset : null;
      }
      if (hostedProvider(owner)) {
        // The sums and signature are shared by every platform. Return each asset once, under
        // the first permitted platform in stable OS/architecture order.
        for (PublishedPlatform platform : providers.getOrDefault(component.id(), List.of())) {
          if (platform.repositoryId() != asset.repositoryId()) continue;
          String filename;
          if (platform.archiveId() == asset.id() && platform.archivePath().equals(asset.path())) {
            filename = platform.filename();
          } else if (platform.shasumsPath().equals(asset.path())) {
            filename = "SHA256SUMS";
          } else if (platform.signaturePath().equals(asset.path())) {
            filename = "SHA256SUMS.sig";
          } else {
            continue;
          }
          String path = TerraformPath.providerPlatformPath(
              component.namespace(), component.name(), component.version(), platform.os(), platform.arch())
              + "/" + filename;
          if (canBrowse.test(path)) {
            return new AssetRecord(asset.id(), asset.repositoryId(), asset.componentId(), asset.assetBlobId(),
                asset.format(), path, PersistenceHashes.pathHash(path), filename, asset.kind(), asset.contentType(),
                asset.size(), asset.lastDownloadedAt(), asset.lastUpdatedAt(), asset.attributes());
          }
        }
        return null;
      }
      return !BrowseAssetVisibility.hidden(asset.format(), asset.path()) && canBrowse.test(asset.path())
          ? asset : null;
    }
  }
}
