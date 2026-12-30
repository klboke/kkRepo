package com.github.klboke.kkrepo.server.browse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.AccessDecisionService;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BrowseNodeDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.TerraformRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPath;
import com.github.klboke.kkrepo.server.RepositoryProtocolController;
import com.github.klboke.kkrepo.server.RepositoryProtocolControllerTestSupport;
import com.github.klboke.kkrepo.server.maven.MavenHostedService;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import com.github.klboke.kkrepo.server.security.NexusLegacyUiCompatibility;
import com.github.klboke.kkrepo.server.security.RepositorySecurityFilter;
import com.github.klboke.kkrepo.server.security.SecurityAuthenticationService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.util.HtmlUtils;

/** Follows the links Browse generates through the security filter, back to the stored Maven path. */
class MavenBrowseLinkTest {
  private static final Pattern FILE_LINK = Pattern.compile("href=\"(/repository/[^\"]+)\"");
  private static final Pattern DIRECTORY_LINK = Pattern.compile("href=\"([^/\"]+/)\">(?!Parent)");
  private static final String BROWSE_ROOT = "/service/rest/repository/browse/maven/";
  private static final RepositoryRecord MAVEN = new RepositoryRecord(
      1L, "maven", RepositoryFormat.MAVEN2, RepositoryType.HOSTED, "maven2-hosted", true, 1L,
      null, null, null, null, null, true, Map.of());

  private final RepositoryDao repositories = mock(RepositoryDao.class);
  private final BrowseNodeDao nodes = mock(BrowseNodeDao.class);
  private final RepositoryHtmlListingService listing = new RepositoryHtmlListingService(
      repositories, nodes, mock(AssetDao.class), mock(ComponentDao.class));
  private RepositorySecurityFilter filter;

  @BeforeEach
  void setUp() {
    when(repositories.findByName("maven")).thenReturn(Optional.of(MAVEN));
    SecurityAuthenticationService authentication = mock(SecurityAuthenticationService.class);
    when(authentication.authenticate(any())).thenReturn(Optional.of(new AuthenticatedSubject(
        "Local", "alice", "NexusAuthorizingRealm", null,
        new PermissionSubject("Local", "alice", Set.of("reader"), null))));
    AccessDecisionService decisions = mock(AccessDecisionService.class);
    when(decisions.decide(any(), any())).thenReturn(AccessDecision.allow());
    filter = new RepositorySecurityFilter(
        authentication, decisions, repositories, mock(AssetDao.class), mock(TerraformRegistryDao.class),
        new ForwardedHeaderPolicy(""), new NexusLegacyUiCompatibility(false));
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "app-1.0-a+b.jar", "app-1.0-a%2Bb.jar", "app-1.0-a#b.jar", "app-1.0-a?b.jar",
      "app-1.0-a b.jar", "app-1.0-a&b.jar", "app-1.0-é.jar"})
  void fileLinksLeadBackToTheStoredPath(String name) throws Exception {
    String directory = "com/acme/app/1.0";
    String stored = directory + "/" + name;
    directory(directory, name);
    Matcher link = FILE_LINK.matcher(listing.renderBrowse("maven", directory).orElseThrow());
    assertEquals(true, link.find());

    assertEquals(stored, storedPathOf(HtmlUtils.htmlUnescape(link.group(1))));
    assertEquals(stored, storedPathOf(BrowseDownloadUrls.asset(MAVEN, stored)));
  }

  @ParameterizedTest
  @ValueSource(strings = {"1.0+build.7", "1.0%2Bbuild.7"})
  void bothSpellingsOfADirectoryReturnTheSameListing(String spelling) throws Exception {
    directory("com/acme/app/1.0+build.7", "app-1.0+build.7.jar");

    ResponseEntity<String> response = browse(BROWSE_ROOT + "com/acme/app/" + spelling + "/");

    assertEquals(200, response.getStatusCode().value());
    assertEquals(listing.renderBrowse("maven", "com/acme/app/1.0+build.7").orElseThrow(), response.getBody());
  }

  @ParameterizedTest
  @ValueSource(strings = {"1.0+build.7", "1.0%2Bbuild.7", "1.0#build", "1.0?build", "1.0 build"})
  void directoryLinksLeadToTheListingOfTheStoredDirectory(String name) throws Exception {
    when(nodes.listChildren(1L, "com/acme/app")).thenReturn(List.of(new BrowseNodeDao.BrowseChild(
        2L, "com/acme/app/" + name, name, 3, null, null, null, null, null, null, true, true)));
    directory("com/acme/app/" + name, "app.jar");
    String parent = BROWSE_ROOT + "com/acme/app/";
    Matcher link = DIRECTORY_LINK.matcher(browse(parent).getBody());
    assertEquals(true, link.find());

    ResponseEntity<String> response = browse(
        URI.create(parent).resolve(HtmlUtils.htmlUnescape(link.group(1))).toString());

    assertEquals(200, response.getStatusCode().value());
    assertEquals(listing.renderBrowse("maven", "com/acme/app/" + name).orElseThrow(), response.getBody());
  }

  @Test
  void redirectToTheSlashFormKeepsTheRequestedSpelling() throws Exception {
    ResponseEntity<String> response = browse(BROWSE_ROOT + "com/acme/app/1.0%2Bbuild.7");

    assertEquals(303, response.getStatusCode().value());
    assertEquals("http://localhost" + BROWSE_ROOT + "com/acme/app/1.0%2Bbuild.7/",
        response.getHeaders().getLocation().toString());
  }

  private void directory(String path, String file) {
    when(nodes.listChildren(1L, path)).thenReturn(List.of(new BrowseNodeDao.BrowseChild(
        3L, path + "/" + file, file, 4, 4L, null, 20L, "application/java-archive", null,
        Instant.EPOCH, false, true)));
  }

  private ResponseEntity<String> browse(String link) throws Exception {
    RepositoryBrowseHtmlController controller = new RepositoryBrowseHtmlController(listing);
    AtomicReference<ResponseEntity<String>> result = new AtomicReference<>();
    open(link, (request, response) -> result.set(controller.browse("maven", (HttpServletRequest) request)));
    return result.get();
  }

  /** The Maven path the hosted repository is asked for when a client opens this link. */
  private String storedPathOf(String link) throws Exception {
    AtomicReference<String> requested = new AtomicReference<>();
    MavenHostedService hosted = mock(MavenHostedService.class);
    when(hosted.get(any(), any(), anyBoolean(), any())).thenAnswer(invocation -> {
      requested.set(invocation.<MavenPath>getArgument(1).path());
      return RepositoryResponse.noBody(200);
    });
    RepositoryProtocolController controller = RepositoryProtocolControllerTestSupport.controller(
        new RepositoryRuntimeRegistry(repositories, 0), new ForwardedHeaderPolicy(""),
        services -> services.hosted = hosted);
    open(link, (request, response) -> controller.get("maven", (HttpServletRequest) request));
    return requested.get();
  }

  private void open(String link, FilterChain endpoint) throws Exception {
    filter.doFilter(
        new MockHttpServletRequest("GET", URI.create(link).getRawPath()), new MockHttpServletResponse(), endpoint);
  }
}
