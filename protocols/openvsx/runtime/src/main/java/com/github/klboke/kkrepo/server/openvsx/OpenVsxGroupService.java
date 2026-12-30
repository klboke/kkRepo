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
    List<OpenVsxExtensionView> all = allViews(runtime, new HashSet<>());
    return switch (path.kind()) {
      case NAMESPACE -> metadata.json(
          metadata.namespaceJson(path.namespace(),
              all.stream()
                  .filter(view -> view.namespace().equalsIgnoreCase(path.namespace()))
                  .toList(),
              baseUrl, repository), headOnly);
      case EXTENSION, PLATFORM_EXTENSION -> {
        List<OpenVsxExtensionView> views = viewsForGroup(
            runtime, path.namespace(), path.extension(), new HashSet<>());
        OpenVsxExtensionView selected = metadata.latest(views, path.targetPlatform());
        if (selected == null) throw notFound(path.rawPath());
        yield metadata.json(metadata.extensionJson(baseUrl, repository, views, selected,
            path.targetPlatform()), headOnly);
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
          metadata.vscodeQueryJson(baseUrl, repository, all, query), headOnly);
      case SEARCH, QUERY -> {
        List<OpenVsxExtensionView> filtered = filter(all, query);
        List<OpenVsxExtensionView> latest = metadata.latestPerExtension(filtered);
        Object body = path.kind() == OpenVsxPath.Kind.SEARCH
            ? metadata.searchJson(baseUrl, repository, latest, query.offset(), query.size(),
                query.includeAllVersions(), filtered)
            : metadata.queryJson(baseUrl, repository, filtered, query.offset(), query.size(),
                filtered);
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
      // The version+platform choice comes from the merged metadata, not from whichever member is
      // tried first: a member with only a universal build must not satisfy an exact-platform
      // request through its own fallback. The member that owns the selected archive is served
      // before the ordered loop.
      RepositoryRuntime preferred =
          preferredFileMember(group, path, effectiveTargetPlatform(path, query), resolving);
      if (preferred != null) {
        try {
          return preferred.type() == RepositoryType.GROUP
              ? routeFile(preferred, path, query, baseUrl, repository, headOnly, resolving)
              : memberService(preferred).get(
                  preferred, path, query, baseUrl, repository, headOnly);
        } catch (RepositoryExceptions.NotFoundException ignored) {
          // The preferred member cannot serve it after all; fall through to the ordered loop.
        } catch (RepositoryExceptions.BadUpstreamException error) {
          last = error;
        }
      }
      for (RepositoryRuntime member : group.members()) {
        if (!eligible(member) || member.id() == preferredId(preferred)) continue;
        try {
          if (member.type() == RepositoryType.GROUP) {
            return routeFile(member, path, query, baseUrl, repository, headOnly, resolving);
          }
          return memberService(member).get(member, path, query, baseUrl, repository, headOnly);
        } catch (RepositoryExceptions.NotFoundException ignored) {
          // Next member.
        } catch (RepositoryExceptions.BadUpstreamException error) {
          last = error;
        } finally {
          resolving.remove(member.id());
        }
      }
      if (last != null) throw last;
      throw new RepositoryExceptions.NotFoundException(path.rawPath());
    } finally {
      resolving.remove(group.id());
    }
  }

  private static long preferredId(RepositoryRuntime preferred) {
    return preferred == null ? -1L : preferred.id();
  }

  /** The platform a file request addresses: the path's own, else the query's. */
  private static String effectiveTargetPlatform(OpenVsxPath path, OpenVsxQuery query) {
    return path.targetPlatform() != null && !path.targetPlatform().isBlank()
        ? path.targetPlatform() : query.targetPlatform();
  }

  /**
   * Member that stores the archive the merged metadata selects for this file request, or null
   * when no member view matches (the ordered loop decides).
   */
  private RepositoryRuntime preferredFileMember(
      RepositoryRuntime group, OpenVsxPath path, String targetPlatform, Set<Long> resolving) {
    List<OpenVsxExtensionView> views = viewsForGroup(
        group, path.namespace(), path.extension(), new HashSet<>());
    OpenVsxExtensionView selected = path.version() == null || path.version().isBlank()
        ? metadata.latest(views, targetPlatform)
        : metadata.findVersion(views, path.version(), targetPlatform);
    if (selected == null) return null;
    for (RepositoryRuntime member : group.members()) {
      if (!eligible(member)) continue;
      List<OpenVsxExtensionView> memberViews;
      try {
        memberViews = switch (member.type()) {
          case HOSTED -> hosted.views(member, path.namespace(), path.extension());
          case PROXY -> proxy.extensionViews(member, path.namespace(), path.extension());
          case GROUP -> viewsForGroup(
              member, path.namespace(), path.extension(), new HashSet<>(resolving));
        };
      } catch (RepositoryExceptions.BadUpstreamException
          | RepositoryExceptions.NotFoundException e) {
        continue;
      }
      if (memberViews.stream().anyMatch(
          view -> view.versionKey().equals(selected.versionKey()))) {
        return member;
      }
    }
    return null;
  }

  private List<OpenVsxExtensionView> allViews(RepositoryRuntime group, Set<Long> resolving) {
    if (!resolving.add(group.id())) return List.of();
    Map<String, OpenVsxExtensionView> merged = new LinkedHashMap<>();
    try {
      for (RepositoryRuntime member : group.members()) {
        if (!eligible(member)) continue;
        List<OpenVsxExtensionView> views;
        try {
          views = member.type() == RepositoryType.GROUP
              ? allViews(member, resolving)
              : memberService(member).allViews(member);
        } catch (RepositoryExceptions.BadUpstreamException | RepositoryExceptions.NotFoundException e) {
          continue;
        }
        for (OpenVsxExtensionView view : views) {
          merged.putIfAbsent(mergeKey(view), view);
        }
      }
    } finally {
      resolving.remove(group.id());
    }
    return List.copyOf(merged.values());
  }

  private List<OpenVsxExtensionView> viewsForGroup(
      RepositoryRuntime group, String namespace, String extension, Set<Long> resolving) {
    return viewsForGroup(group, namespace, extension, null, null, resolving);
  }

  /**
   * Merged member views of one extension. With an explicit version, proxy members resolve that
   * version through their own upstream metadata first (like a direct proxy read), so the first
   * group read of a historical version carries the correct projection instead of a synthetic
   * reuse of a different version.
   */
  private List<OpenVsxExtensionView> viewsForGroup(
      RepositoryRuntime group, String namespace, String extension, String version,
      String targetPlatform, Set<Long> resolving) {
    if (!resolving.add(group.id())) return List.of();
    Map<String, OpenVsxExtensionView> merged = new LinkedHashMap<>();
    try {
      for (RepositoryRuntime member : group.members()) {
        if (!eligible(member)) continue;
        List<OpenVsxExtensionView> views;
        try {
          views = switch (member.type()) {
            case HOSTED -> hosted.views(member, namespace, extension);
            case PROXY -> version == null || OpenVsxMetadata.versionAlias(version)
                ? proxy.extensionViews(member, namespace, extension)
                : proxy.resolveVersionViews(member, namespace, extension, version, targetPlatform);
            case GROUP -> viewsForGroup(
                member, namespace, extension, version, targetPlatform, resolving);
          };
        } catch (RepositoryExceptions.BadUpstreamException | RepositoryExceptions.NotFoundException e) {
          continue;
        }
        for (OpenVsxExtensionView view : views) {
          merged.putIfAbsent(mergeKey(view), view);
        }
      }
    } finally {
      resolving.remove(group.id());
    }
    return List.copyOf(merged.values());
  }

  private static String mergeKey(OpenVsxExtensionView view) {
    return view.extensionId().toLowerCase(java.util.Locale.ROOT) + "@" + view.versionKey();
  }

  private static List<OpenVsxExtensionView> filter(
      List<OpenVsxExtensionView> views, OpenVsxQuery query) {
    return OpenVsxFilters.apply(views, query);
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

  private interface MemberService {
    RepositoryResponse get(
        RepositoryRuntime runtime, OpenVsxPath path, OpenVsxQuery query, String baseUrl,
        String repository, boolean headOnly);

    List<OpenVsxExtensionView> allViews(RepositoryRuntime runtime);
  }
}
