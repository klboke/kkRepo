package com.github.klboke.kkrepo.server.raw;

import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.util.function.Function;
import org.springframework.stereotype.Service;

@Service
public class RawGroupService {
  private final RawHostedService hosted;
  private final RawProxyService proxy;

  public RawGroupService(RawHostedService hosted, RawProxyService proxy) {
    this.hosted = hosted;
    this.proxy = proxy;
  }

  public RepositoryResponse get(RepositoryRuntime group, String rawPath, boolean headOnly) {
    return getFromMembers(group, rawPath, member -> dispatch(member, rawPath, headOnly));
  }

  /** Keep the format's read policy while probing members in group order. */
  public RepositoryResponse getFromMembers(
      RepositoryRuntime group, String rawPath, Function<RepositoryRuntime, RepositoryResponse> readMember) {
    if (!group.isGroup()) {
      throw new IllegalStateException("RawGroupService.get called on non-group " + group.name());
    }
    if (group.members().isEmpty()) {
      throw new RepositoryExceptions.NotFoundException(rawPath);
    }
    for (RepositoryRuntime member : group.members()) {
      try {
        return readMember.apply(member);
      } catch (RepositoryExceptions.NotFoundException ignored) {
        // try next member
      } catch (RepositoryExceptions.BadUpstreamException e) {
        // Nexus group repositories only return successful member responses; keep probing.
      } catch (RepositoryExceptions.MethodNotAllowed ignored) {
        // member cannot serve this read; skip
      }
    }
    throw new RepositoryExceptions.NotFoundException(rawPath);
  }

  private RepositoryResponse dispatch(RepositoryRuntime member, String rawPath, boolean headOnly) {
    return switch (member.type()) {
      case HOSTED -> hosted.get(member, rawPath, headOnly);
      case PROXY -> proxy.get(member, rawPath, headOnly);
      case GROUP -> get(member, rawPath, headOnly);
    };
  }
}
