package com.github.klboke.kkrepo.server.management;

import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao.AssetWithBlob;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import java.util.ArrayList;
import java.util.Comparator;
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
   * each with its stored assets in ascending id order. {@link CandidatePage#next()} is null when
   * no repository can hold a further match.
   */
  public CandidatePage fetch(
      List<RepositoryRecord> repositories, ComponentSearchFilter filter, Cursor after, int limit) {
    List<ComponentAt> found = new ArrayList<>(limit);
    Cursor next = null;
    for (int index = 0; index < repositories.size(); index++) {
      RepositoryRecord repository = repositories.get(index);
      if (after != null && repository.id() < after.repositoryId()) {
        continue;
      }
      long cursor = after != null && repository.id() == after.repositoryId() ? after.componentId() : 0;
      int wanted = limit - found.size();
      List<ComponentRecord> batch =
          componentDao.listSearchPage(repository.id(), repository.format(), filter, cursor, wanted);
      batch.forEach(component -> found.add(new ComponentAt(repository, component)));
      if (found.size() == limit) {
        // A full page cannot tell whether a match follows, so it always offers a next position.
        next = new Cursor(repository.id(), found.getLast().component().id());
        break;
      }
    }
    return new CandidatePage(withAssets(found), next);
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

  /** Loads the assets of a batch in a bounded number of queries. */
  private List<Candidate> withAssets(List<ComponentAt> found) {
    if (found.isEmpty()) {
      return List.of();
    }
    Map<Long, List<AssetRecord>> byComponent = new LinkedHashMap<>();
    for (AssetRecord asset : assetDao.listAssetsByComponents(
        found.stream().map(at -> at.component().id()).toList())) {
      if (asset.id() != null && asset.componentId() != null) {
        byComponent.computeIfAbsent(asset.componentId(), ignored -> new ArrayList<>()).add(asset);
      }
    }
    Map<Long, AssetBlobRecord> blobs = assetDao.findBlobsByIds(byComponent.values().stream()
        .flatMap(List::stream)
        .map(AssetRecord::assetBlobId)
        .filter(Objects::nonNull)
        .distinct()
        .toList());
    List<Candidate> candidates = new ArrayList<>(found.size());
    for (ComponentAt at : found) {
      List<AssetWithBlob> assets = byComponent.getOrDefault(at.component().id(), List.of()).stream()
          .filter(asset -> asset.repositoryId() == at.repository().id()
              && asset.format() == at.repository().format())
          .sorted(Comparator.comparingLong(AssetRecord::id))
          .map(asset -> new AssetWithBlob(
              asset, asset.assetBlobId() == null ? null : blobs.get(asset.assetBlobId())))
          .toList();
      candidates.add(new Candidate(at.repository(), at.component(), assets));
    }
    return candidates;
  }

  private record ComponentAt(RepositoryRecord repository, ComponentRecord component) {}

  /** A position in the walk: the last component returned and its repository. */
  public record Cursor(long repositoryId, long componentId) {}

  public record Candidate(
      RepositoryRecord repository, ComponentRecord component, List<AssetWithBlob> assets) {}

  public record CandidatePage(List<Candidate> items, Cursor next) {}
}
