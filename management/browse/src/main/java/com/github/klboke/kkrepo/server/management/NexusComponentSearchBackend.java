package com.github.klboke.kkrepo.server.management;

import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao.AssetWithBlob;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao.SearchPage;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * The only query execution behind the Nexus search APIs ({@code /v1/search} and
 * {@code /v1/search/assets}): matching components and loading their assets, and the plain
 * repository asset listing.
 *
 * <p>Callers resolve and authorize the repositories, parse the request into a
 * {@link ComponentSearchFilter}, and apply permissions and response shaping themselves. This
 * implementation walks the repositories in the given order and each repository's components by
 * ascending id, with index-backed SQL; the {@link Cursor} is that position and nothing else.
 */
@Component
public class NexusComponentSearchBackend {
  private final ComponentDao componentDao;
  private final AssetDao assetDao;

  public NexusComponentSearchBackend(ComponentDao componentDao, AssetDao assetDao) {
    this.componentDao = componentDao;
    this.assetDao = assetDao;
  }

  /**
   * Returns up to {@code limit} matching components after {@code after} (null: from the start),
   * without their assets. One more component is looked up to set {@link CandidatePage#next()},
   * which is null when no further component matches. At most {@code maxExamined} (positive)
   * documents are read for keywords that no index narrows; a page that stops there has a next
   * position after the last document read, whatever it found.
   */
  public CandidatePage fetch(
      List<RepositoryRecord> repositories, ComponentSearchFilter filter, Cursor after, int limit,
      int maxExamined) {
    List<Candidate> found = new ArrayList<>(limit + 1);
    int examined = 0;
    for (RepositoryRecord repository : repositories) {
      if (after != null && repository.id() < after.repositoryId()) {
        continue;
      }
      long cursor = after != null && repository.id() == after.repositoryId() ? after.componentId() : 0;
      // A repository read to its end leaves a part of the budget for the next one.
      SearchPage page = componentDao.listSearchPage(repository.id(), repository.format(), filter, cursor,
          limit + 1 - found.size(), maxExamined - examined);
      examined += page.examined();
      page.components().forEach(component -> found.add(new Candidate(repository, component)));
      if (found.size() > limit) {
        Candidate last = found.get(limit - 1);
        return new CandidatePage(List.copyOf(found.subList(0, limit)),
            new Cursor(last.repository().id(), last.component().id()), examined);
      }
      if (page.resumeAfter() != null) {
        return new CandidatePage(
            List.copyOf(found), new Cursor(repository.id(), page.resumeAfter()), examined);
      }
    }
    return new CandidatePage(List.copyOf(found), null, examined);
  }

  /**
   * One page of a repository's stored assets after {@code afterAssetId}, in ascending id order,
   * optionally only those of the components named {@code componentName} exactly: the unfiltered
   * {@code /v1/search/assets} listing, which also returns assets without a component.
   */
  public List<AssetWithBlob> repositoryAssets(
      long repositoryId, String componentName, long afterAssetId, int limit) {
    return componentName == null
        ? assetDao.listAssetWithBlobPage(repositoryId, afterAssetId, limit)
        : assetDao.listAssetWithBlobPageByComponentName(repositoryId, componentName, afterAssetId, limit);
  }

  /** The stored attributes of the given components, by component id, in one query. */
  public Map<Long, Map<String, Object>> componentAttributes(List<Long> componentIds) {
    return componentIds.isEmpty() ? Map.of() : componentDao.findAttributesByIds(componentIds);
  }

  /** Adds the stored blob metadata of the given assets, in the same order. */
  public List<AssetWithBlob> withBlobs(List<AssetRecord> assets) {
    Map<Long, AssetBlobRecord> blobs = assetDao.findBlobsByIds(assets.stream()
        .map(AssetRecord::assetBlobId)
        .filter(Objects::nonNull)
        .distinct()
        .toList());
    return assets.stream()
        .map(asset -> new AssetWithBlob(
            asset, asset.assetBlobId() == null ? null : blobs.get(asset.assetBlobId())))
        .toList();
  }

  /** The stored assets of each component, by component id and in ascending asset id order. */
  public Map<Long, List<AssetRecord>> assetsByComponent(List<Candidate> components) {
    Map<Long, List<AssetRecord>> byComponent = new HashMap<>();
    if (!components.isEmpty()) {
      assetDao.listAssetsByComponents(components.stream().map(at -> at.component().id()).toList()).stream()
          .sorted(Comparator.comparingLong(AssetRecord::id))
          .forEach(asset -> byComponent.computeIfAbsent(asset.componentId(), ignored -> new ArrayList<>())
              .add(asset));
    }
    return byComponent;
  }

  /**
   * The next stored assets of the given components, in the order of the list and by ascending id
   * inside each component, skipping those of the first component up to {@code afterAssetId}.
   * Fewer than {@code limit} assets mean that no listed component has more.
   */
  public List<ComponentAsset> assets(List<Candidate> components, long afterAssetId, int limit) {
    List<ComponentAsset> found = new ArrayList<>(limit);
    long after = afterAssetId;
    int from = 0;
    while (from < components.size() && found.size() < limit) {
      // Component ids ascend within one repository only.
      long repositoryId = components.get(from).repository().id();
      Map<Long, Candidate> sameRepository = new LinkedHashMap<>();
      for (; from < components.size() && components.get(from).repository().id() == repositoryId; from++) {
        sameRepository.put(components.get(from).component().id(), components.get(from));
      }
      assetDao.listAssetPageByComponents(sameRepository.keySet(), after, limit - found.size())
          .forEach(asset -> found.add(new ComponentAsset(sameRepository.get(asset.componentId()), asset)));
      after = 0;
    }
    return found;
  }

  /** A position in the walk: the last component returned or examined and its repository. */
  public record Cursor(long repositoryId, long componentId) {}

  public record Candidate(RepositoryRecord repository, ComponentRecord component) {}

  public record ComponentAsset(Candidate owner, AssetRecord asset) {}

  /** {@code examined} counts the documents read for keywords that no index narrows. */
  public record CandidatePage(List<Candidate> items, Cursor next, int examined) {}
}
