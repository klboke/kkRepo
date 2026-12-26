package com.github.klboke.kkrepo.server.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.AccessDecisionService;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.TerraformRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** Each WinGet route needs exactly one permission; holding another one must not open it. */
class WingetRepositoryPermissionTest {
  @ParameterizedTest
  @CsvSource({
      "GET,api/information,READ",
      "POST,api/manifestSearch,READ",
      "POST,manifestSearch,READ",
      "POST,manifestSearch/,READ",
      "GET,packageManifests/Contoso.Tool,READ",
      "POST,packageManifests,ADD",
      "POST,packageManifests/manifestSearch,ADD",
      "PUT,packageManifests/Contoso.Tool,EDIT",
      "PUT,manifestSearch,EDIT",
      "DELETE,packageManifests/Contoso.Tool,DELETE"})
  void routesRequireTheirOwnPermission(String method, String path, PermissionAction required)
      throws Exception {
    for (PermissionAction granted : new PermissionAction[] {PermissionAction.READ,
        PermissionAction.ADD, PermissionAction.EDIT, PermissionAction.DELETE}) {
      MockHttpServletResponse response = new MockHttpServletResponse();
      MockFilterChain chain = new MockFilterChain();

      filter(granted).doFilter(
          new MockHttpServletRequest(method, "/repository/winget/" + path), response, chain);

      if (granted == required) {
        assertNotNull(chain.getRequest(), granted + " must allow " + method + " " + path);
      } else {
        assertNull(chain.getRequest(), granted + " must not allow " + method + " " + path);
        assertEquals(403, response.getStatus());
      }
    }
  }

  private static RepositorySecurityFilter filter(PermissionAction granted) {
    var authentication = mock(SecurityAuthenticationService.class);
    when(authentication.authenticate(any())).thenReturn(Optional.of(new AuthenticatedSubject(
        "Local", "alice", "NexusAuthorizingRealm", null,
        new PermissionSubject("Local", "alice", Set.of(), null))));
    var decisions = mock(AccessDecisionService.class);
    when(decisions.decide(any(), any())).thenAnswer(invocation ->
        invocation.getArgument(1, RepositoryPermission.class).action() == granted
            ? AccessDecision.allow() : AccessDecision.deny("missing permission"));
    var registry = mock(RepositoryRuntimeRegistry.class);
    when(registry.findRecordByName("winget")).thenReturn(Optional.of(new RepositoryRecord(
        1L, "winget", RepositoryFormat.WINGET, RepositoryType.HOSTED, "winget-hosted", true, 1L,
        null, null, null, null, "ALLOW", true, Map.of())));
    return new RepositorySecurityFilter(authentication, decisions, registry, mock(AssetDao.class),
        mock(TerraformRegistryDao.class), new ForwardedHeaderPolicy(""),
        new NexusLegacyUiCompatibility(false));
  }
}
