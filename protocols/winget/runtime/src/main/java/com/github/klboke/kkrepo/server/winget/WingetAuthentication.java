package com.github.klboke.kkrepo.server.winget;

import static com.github.klboke.kkrepo.protocol.winget.WingetProtocol.object;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Advertise the existing OIDC realm to native clients. The normal repository filter verifies access. */
@Component
public final class WingetAuthentication {
  private final Set<String> sources;
  private final String resource;
  private final String scope;

  public WingetAuthentication(@Value("${kkrepo.winget.entra-sources:}") String sources,
      @Value("${kkrepo.winget.entra-resource:}") String resource,
      @Value("${kkrepo.winget.entra-scope:}") String scope) {
    this.sources = Arrays.stream(sources.split(",")).map(String::trim).filter(s -> !s.isEmpty())
        .collect(Collectors.toUnmodifiableSet());
    this.resource = resource.trim();
    this.scope = scope.trim();
    if ((!this.sources.isEmpty() && this.resource.isBlank()) || this.resource.length() > 512
        || this.scope.length() > 512) throw new IllegalArgumentException("Invalid WinGet Entra resource or scope");
  }

  void describe(String name, ObjectNode target) {
    if (!sources.contains(name)) return;
    var auth = object().put("AuthenticationType", "microsoftEntraId");
    var info = auth.putObject("MicrosoftEntraIdAuthenticationInfo").put("Resource", resource);
    if (!scope.isEmpty()) info.put("Scope", scope);
    target.set("Authentication", auth);
  }
}
