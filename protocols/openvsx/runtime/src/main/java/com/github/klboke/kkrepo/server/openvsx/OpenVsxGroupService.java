package com.github.klboke.kkrepo.server.openvsx;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.protocol.openvsx.OpenVsxPath;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/** Ordered Open VSX group resolution. First online member wins each version/route. */
@Service
public class OpenVsxGroupService {
  private final OpenVsxHostedService hosted;
  private final OpenVsxProxyService proxy;
  private final OpenVsxMetadata metadata;

  public OpenVsxGroupService(
      OpenVsxHostedService hosted, OpenVsxProxyService proxy, OpenVsxMetadata metadata) {
    this.hosted = hosted;
    this.proxy = proxy;
    this.metadata = metadata;
  }

  public RepositoryResponse get(
      RepositoryRuntime runtime,
      OpenVsxPath path,
      OpenVsxQuery query,
      String baseUrl,
      String repository,
      boolean headOnly) {
    requireGroup(runtime);
    if (path.kind() == OpenVsxPath.Kind.ROOT) {
      byte[] bytes = "Open VSX group repository\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
      return headOnly
          ? RepositoryResponse.noBody(200, bytes.length, "text/plain", null, null)
          : RepositoryResponse.ok(new java.io.ByteArrayInputStream(bytes), bytes.length, "text/plain",
              null, null);
    }
    if (path.file()) {
      return routeFile(runtime, path, query, baseUrl, repository, headOnly, new HashSet<>());
    }
    if (path.kind() == OpenVsxPath.Kind.REGISTRY_VERSION) {
      return metadata.json(metadata.registryVersion("kkrepo-openvsx-1", 268435456L), headOnly);
    }
    return switch (path.kind()) {
      case NAMESPACE -> metadata.json(
          metadata.namespaceJson(path.namespace(),
              allViews(runtime, new HashSet<>()).stream()
                  .filter(view -> view.namespace().equalsIgnoreCase(path.namespace()))
                  .toList(),
              baseUrl, repository), headOnly);
      case EXTENSION, PLATFORM_EXTENSION -> {
        List<OpenVsxExtensionView> views = viewsForGroup(
            runtime, path.namespace(), path.extension(), new HashSet<>());
        String targetPlatform = effectiveTargetPlatform(path, query);
        OpenVsxExtensionView selected = metadata.latest(views, targetPlatform);
        if (selected == null) throw notFound(path.rawPath());
        yield metadata.json(metadata.extensionJson(baseUrl, repository, views, selected,
            targetPlatform), headOnly);
      }
      case EXTENSION_VERSION, PLATFORM_VERSION -> {
        List<OpenVsxExtensionView> views = viewsForGroup(
            runtime, path.namespace(), path.extension(), path.version(), path.targetPlatform(),
            new HashSet<>());
        OpenVsxExtensionView selected = metadata.findVersion(views, path.version(),
            path.targetPlatform());
        if (selected == null) throw notFound(path.rawPath());
        yield metadata.json(metadata.extensionJson(baseUrl, repository, views, selected,
            path.targetPlatform()), headOnly);
      }
      case EXTENSION_VERSIONS, PLATFORM_VERSIONS -> metadata.json(
          metadata.versionsJson(baseUrl, repository,
              viewsForGroup(runtime, path.namespace(), path.extension(), new HashSet<>()),
              query.offset(), query.size(), path.targetPlatform()), headOnly);
      case VERSION_REFERENCES, PLATFORM_VERSION_REFERENCES -> metadata.json(
          metadata.versionReferencesJson(baseUrl, repository,
              viewsForGroup(runtime, path.namespace(), path.extension(), new HashSet<>()),
              query.offset(), query.size(), path.targetPlatform()), headOnly);
      case VSCODE_QUERY -> metadata.json(
          metadata.vscodeQueryJson(
              baseUrl, repository, allViews(runtime, new HashSet<>()), query), headOnly);
      case SEARCH, QUERY -> {
        List<OpenVsxExtensionView> filtered =
            OpenVsxFilters.apply(allViews(runtime, new HashSet<>()), query);
        List<OpenVsxExtensionView> latest = metadata.latestPerExtension(
            filtered, query.targetPlatform());
        Object body = path.kind() == OpenVsxPath.Kind.SEARCH
            ? metadata.searchJson(baseUrl, repository, latest, query.offset(), query.size(),
                query.includeAllVersions(), query.targetPlatform())
            : metadata.queryJson(baseUrl, repository, filtered, query.offset(), query.size(),
                filtered, query.targetPlatform());
        yield metadata.json(body, headOnly);
      }
      case VSCODE_LATEST -> {
        List<OpenVsxExtensionView> views = viewsForGroup(
            runtime, path.namespace(), path.extension(), new HashSet<>());
        Map<String, Object> latest = metadata.vscodeLatestJson(baseUrl, repository, views);
        if (latest == null) throw notFound(path.rawPath());
        yield metadata.json(latest, headOnly);
      }
      case REVIEWS -> metadata.json(
          Map.of("reviews", List.of(), "offset", 0, "totalSize", 0), headOnly);
      default -> throw notFound(path.rawPath());
    };
  }

  public RepositoryResponse getItem(
      RepositoryRuntime runtime,
      String namespace,
      String extension,
      OpenVsxQuery query,
      String baseUrl,
      String repository,
      boolean headOnly) {
    requireGroup(runtime);
    List<OpenVsxExtensionView> views = viewsForGroup(
        runtime, namespace, extension, new HashSet<>());
    OpenVsxExtensionView selected = metadata.latest(views, query.targetPlatform());
    if (selected == null) {
      throw notFound(namespace + "/" + extension);
    }
    return metadata.json(metadata.itemJson(baseUrl, repository, selected), headOnly);
  }

  private RepositoryResponse routeFile(
      RepositoryRuntime group,
      OpenVsxPath path,
      OpenVsxQuery query,
      String baseUrl,
      String repository,
      boolean headOnly,
      Set<Long> resolving) {
    if (!resolving.add(group.id())) {
      throw new RepositoryExceptions.BadUpstreamException("Open VSX group cycle detected");
    }
    RepositoryExceptions.BadUpstreamException last = null;
    try {
      for (RepositoryRuntime member : fileMembers(group, path, effectiveTargetPlatform(path, query))) {
        try {
          if (member.type() == RepositoryType.GROUP) {
            return routeFile(member, path, query, baseUrl, repository, headOnly, resolving);
          }
          return memberService(member).get(member, path, query, baseUrl, repository, headOnly);
        } catch (RepositoryExceptions.NotFoundException ignored) {
          // Next member.
        } catch (RepositoryExceptions.BadUpstreamException error) {
          last = error;
        }
      }
      if (last != null) throw last;
      throw new RepositoryExceptions.NotFoundException(path.rawPath());
    } finally {
      resolving.remove(group.id());
    }
  }

  /** The platform a request addresses: the path's own, else the query's. */
  private static String effectiveTargetPlatform(OpenVsxPath path, OpenVsxQuery query) {
    return path.targetPlatform() != null && !path.targetPlatform().isBlank()
        ? path.targetPlatform() : query.targetPlatform();
  }

  /**
   * Members that may serve a file. Once the merged metadata selects a build, only its owners
   * qualify: another member would answer with a different archive, even when an owner is down.
   */
  private List<RepositoryRuntime> fileMembers(
      RepositoryRuntime group, OpenVsxPath path, String targetPlatform) {
    List<MemberViews> members = memberViews(group, path.namespace(), path.extension(),
        path.version(), targetPlatform, new HashSet<>());
    OpenVsxExtensionView selected =
        metadata.findVersion(merge(members), path.version(), targetPlatform);
    if (selected == null) {
      return group.members().stream().filter(OpenVsxGroupService::eligible).toList();
    }
    return members.stream()
        .filter(member -> member.views().stream()
            .anyMatch(view -> view.versionKey().equals(selected.versionKey())))
        .map(MemberViews::member)
        .toList();
  }

  private List<OpenVsxExtensionView> allViews(RepositoryRuntime group, Set<Long> resolving) {
    if (!resolving.add(group.id())) return List.of();
    List<MemberViews> members = new ArrayList<>();
    try {
      for (RepositoryRuntime member : group.members()) {
        if (!eligible(member)) continue;
        try {
          members.add(new MemberViews(member, member.type() == RepositoryType.GROUP
              ? allViews(member, resolving)
              : memberService(member).allViews(member)));
        } catch (RepositoryExceptions.BadUpstreamException | RepositoryExceptions.NotFoundException e) {
          // The other members still answer.
        }
      }
    } finally {
      resolving.remove(group.id());
    }
    return merge(members);
  }

  private List<OpenVsxExtensionView> viewsForGroup(
      RepositoryRuntime group, String namespace, String extension, Set<Long> resolving) {
    return viewsForGroup(group, namespace, extension, null, null, resolving);
  }

  private List<OpenVsxExtensionView> viewsForGroup(
      RepositoryRuntime group, String namespace, String extension, String version,
      String targetPlatform, Set<Long> resolving) {
    return merge(memberViews(
        group, namespace, extension, version, targetPlatform, resolving));
  }

  /**
   * Views of one extension by member, in group order. With an explicit version, proxy members
   * resolve it through its own upstream metadata first, like a direct proxy read.
   */
  private List<MemberViews> memberViews(
      RepositoryRuntime group, String namespace, String extension, String version,
      String targetPlatform, Set<Long> resolving) {
    if (!resolving.add(group.id())) return List.of();
    List<MemberViews> members = new ArrayList<>();
    try {
      for (RepositoryRuntime member : group.members()) {
        if (!eligible(member)) continue;
        try {
          members.add(new MemberViews(member, switch (member.type()) {
            case HOSTED -> hosted.views(member, namespace, extension);
            case PROXY -> version == null || OpenVsxMetadata.versionAlias(version)
                ? proxy.extensionViews(member, namespace, extension)
                : proxy.resolveVersionViews(member, namespace, extension, version, targetPlatform);
            case GROUP -> viewsForGroup(
                member, namespace, extension, version, targetPlatform, resolving);
          }));
        } catch (RepositoryExceptions.BadUpstreamException | RepositoryExceptions.NotFoundException e) {
          // The other members still answer.
        }
      }
    } finally {
      resolving.remove(group.id());
    }
    return members;
  }

  /** The first member wins each build. */
  private static List<OpenVsxExtensionView> merge(List<MemberViews> members) {
    Map<String, OpenVsxExtensionView> merged = new LinkedHashMap<>();
    for (MemberViews member : members) {
      for (OpenVsxExtensionView view : member.views()) merged.putIfAbsent(mergeKey(view), view);
    }
    return List.copyOf(merged.values());
  }

  private static String mergeKey(OpenVsxExtensionView view) {
    return view.extensionId().toLowerCase(java.util.Locale.ROOT) + "@" + view.versionKey();
  }

  private MemberService memberService(RepositoryRuntime member) {
    return switch (member.format()) {
      case OPENVSX -> switch (member.type()) {
        case HOSTED -> new MemberService() {
          @Override public RepositoryResponse get(
              RepositoryRuntime runtime, OpenVsxPath path, OpenVsxQuery query, String baseUrl,
              String repository, boolean headOnly) {
            return hosted.get(runtime, path, query, baseUrl, repository, headOnly);
          }
          @Override public List<OpenVsxExtensionView> allViews(RepositoryRuntime runtime) {
            return hosted.views(runtime);
          }
        };
        case PROXY -> new MemberService() {
          @Override public RepositoryResponse get(
              RepositoryRuntime runtime, OpenVsxPath path, OpenVsxQuery query, String baseUrl,
              String repository, boolean headOnly) {
            return proxy.get(runtime, path, query, baseUrl, repository, headOnly);
          }
          @Override public List<OpenVsxExtensionView> allViews(RepositoryRuntime runtime) {
            return proxy.allViews(runtime);
          }
        };
        case GROUP -> throw new RepositoryExceptions.BadUpstreamException(
            "Nested Open VSX groups must be resolved through the group path");
      };
      default -> throw new RepositoryExceptions.BadUpstreamException(
          "Open VSX group member has a different format");
    };
  }

  private static boolean eligible(RepositoryRuntime member) {
    return member.online() && member.format() == RepositoryFormat.OPENVSX;
  }

  private static void requireGroup(RepositoryRuntime runtime) {
    if (!runtime.isGroup()) {
      throw new RepositoryExceptions.MethodNotAllowed(
          "Open VSX group reads are only available on group repositories");
    }
  }

  private static RepositoryExceptions.NotFoundException notFound(String path) {
    return new RepositoryExceptions.NotFoundException(path);
  }

  private record MemberViews(RepositoryRuntime member, List<OpenVsxExtensionView> views) {
  }

  private interface MemberService {
    RepositoryResponse get(
        RepositoryRuntime runtime, OpenVsxPath path, OpenVsxQuery query, String baseUrl,
        String repository, boolean headOnly);

    List<OpenVsxExtensionView> allViews(RepositoryRuntime runtime);
  }
}
