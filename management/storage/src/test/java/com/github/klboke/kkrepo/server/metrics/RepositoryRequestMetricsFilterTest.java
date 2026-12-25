package com.github.klboke.kkrepo.server.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.server.runtime.RepositoryRequestAttributes;
import com.github.klboke.kkrepo.server.runtime.metrics.KkRepoMetrics;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.RepositorySecurityFilter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RepositoryRequestMetricsFilterTest {

  @Test
  void malformedRepositoryNamesStillReachRequestValidation() throws Exception {
    for (String path : new String[] {"/repository/repo%/content", "/v2/repo%FF/manifests/latest"}) {
      SimpleMeterRegistry registry = new SimpleMeterRegistry();
      RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(
          new KkRepoMetrics(registry), true, "");
      MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
      MockHttpServletResponse response = new MockHttpServletResponse();
      int[] calls = {0};

      filter.doFilter(request, response, (req, resp) -> {
        calls[0]++;
        response.sendError(400, "Invalid repository URI path");
      });

      assertEquals(1, calls[0]);
      assertEquals(400, response.getStatus());
      assertEquals("Invalid repository URI path", response.getErrorMessage());
      assertTrue(registry.find("kkrepo_repository_requests_total").counters().isEmpty());
    }
  }

  @Test
  void recordsLowCardinalityRRepositoryOperations() throws Exception {
    String[][] requests = {
        {"GET", "/repository/cran/src/contrib/PACKAGES.gz", "r_packages_index"},
        {"PUT", "/repository/cran/src/contrib/demo_1.0.0.tar.gz", "r_package_publish"},
        {"DELETE", "/repository/cran/src/contrib/demo_1.0.0.tar.gz", "r_package_delete"},
        {"HEAD", "/repository/cran/src/contrib/demo_1.0.0.tar.gz", "r_package_head"},
        {"GET", "/repository/cran/src/contrib/demo_1.0.0.tar.gz", "r_package_download"},
        {"GET", "/repository/cran/src/contrib/PACKAGES.rds", "r_content"},
    };

    for (String[] item : requests) {
      SimpleMeterRegistry registry = new SimpleMeterRegistry();
      RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(
          new KkRepoMetrics(registry), true, "");
      MockHttpServletRequest request = new MockHttpServletRequest(item[0], item[1]);
      MockHttpServletResponse response = new MockHttpServletResponse();
      FilterChain chain = (req, resp) -> req.setAttribute(
          RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE,
          repository("cran", RepositoryFormat.R, RepositoryType.HOSTED));

      filter.doFilter(request, response, chain);

      assertNotNull(registry.find("kkrepo_repository_requests_total")
          .tags("operation", item[2], "status", "200")
          .counter(), item[2]);
    }
  }

  @Test
  void recordsLowCardinalityArchOperations() throws Exception {
    String packagePath = "/repository/arch/demo-1.0-1-x86_64.pkg.tar.zst";
    String[][] requests = {
        {"GET", "/repository/arch/core.db", "arch_database"},
        {"GET", "/repository/arch/core.db.tar.gz", "arch_database"},
        {"GET", "/repository/arch/core.db.tar.zst", "arch_database"},
        {"GET", "/repository/arch/core.files", "arch_database"},
        {"GET", "/repository/arch/core.files.tar.gz", "arch_database"},
        {"GET", "/repository/arch/core.files.tar.xz", "arch_database"},
        {"GET", "/repository/arch/core.files.tar.zst", "arch_database"},
        {"GET", "/repository/arch/core.db.sig", "arch_signature"},
        {"GET", packagePath + ".sig", "arch_signature"},
        {"GET", packagePath, "arch_package_download"},
        {"HEAD", packagePath, "arch_package_download"},
        {"PUT", packagePath, "arch_package_publish"},
        {"DELETE", packagePath, "arch_package_delete"},
        {"PUT", "/repository/arch/demo-1.0-1-any.pkg.tar", "arch_package_publish"},
        {"GET", "/repository/arch/public-key", "arch_request"},
    };

    for (String[] item : requests) {
      SimpleMeterRegistry registry = new SimpleMeterRegistry();
      new RepositoryRequestMetricsFilter(new KkRepoMetrics(registry), true, "").doFilter(
          new MockHttpServletRequest(item[0], item[1]),
          new MockHttpServletResponse(),
          (req, resp) -> req.setAttribute(
              RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE,
              repository("arch", RepositoryFormat.ARCH, RepositoryType.HOSTED)));

      assertNotNull(registry.find("kkrepo_repository_requests_total")
          .tags("operation", item[2], "status", "200")
          .counter(), item[0] + " " + item[1]);
    }
  }

  @Test
  void recordsLowCardinalityAptOperations() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(
        new KkRepoMetrics(registry), true, "");
    String[][] requests = {
        {"GET", "/repository/apt-hosted/gpg.key", "apt_public_key"},
        {"GET", "/repository/apt-hosted/dists/stable/InRelease", "apt_release_metadata"},
        {"GET", "/repository/apt-hosted/dists/stable/Release", "apt_release_metadata"},
        {"GET", "/repository/apt-hosted/dists/stable/Release.gpg", "apt_release_metadata"},
        {"GET", "/repository/apt-hosted/dists/stable/main/binary-amd64/Packages.gz", "apt_package_index"},
        {"GET", "/repository/apt-hosted/dists/stable/main/source/Sources.xz", "apt_package_index"},
        {"GET", "/repository/apt-hosted/dists/stable/main/binary-amd64/by-hash/SHA256/digest", "apt_package_index"},
        {"GET", "/repository/apt-hosted/pool/d/demo/demo_1_amd64.deb", "apt_package_download"},
        {"PUT", "/repository/apt-hosted/pool/d/demo/demo_1_amd64.deb", "apt_package_upload"},
        {"POST", "/repository/apt-hosted/pool/d/demo/demo_1_amd64.deb", "apt_package_upload"},
        {"DELETE", "/repository/apt-hosted/pool/d/demo/demo_1_amd64.deb", "apt_package_delete"},
        {"GET", "/repository/apt-hosted/unknown", "apt_repository"},
    };

    for (String[] item : requests) {
      MockHttpServletRequest request = new MockHttpServletRequest(item[0], item[1]);
      MockHttpServletResponse response = new MockHttpServletResponse();
      FilterChain chain = (req, resp) -> req.setAttribute(
          RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE,
          repository("apt-hosted", RepositoryFormat.APT, RepositoryType.HOSTED));
      filter.doFilter(request, response, chain);
      assertNotNull(registry.find("kkrepo_repository_requests_total")
          .tags("operation", item[2], "status", "200")
          .counter(), item[2]);
    }
  }

  @Test
  void recordsLowCardinalityHuggingFaceOperations() throws Exception {
    String[][] requests = {
        {"GET", "/repository/hf/api/models/org/model", "huggingface_model_info"},
        {"GET", "/repository/hf/api/models/org/model/tree/main", "huggingface_tree"},
        {"POST", "/repository/hf/api/models/org/model/paths-info/main", "huggingface_paths_info"},
        {"GET", "/repository/hf/api/models/org/model/refs", "huggingface_refs"},
        {"GET", "/repository/hf/org/model/resolve/main/config.json", "huggingface_file_download"},
        {"HEAD", "/repository/hf/org/model/resolve/main/config.json", "huggingface_file_head"},
        {"GET", "/repository/hf/org/model/unknown", "huggingface_repository"},
    };

    for (String[] item : requests) {
      SimpleMeterRegistry registry = new SimpleMeterRegistry();
      RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(
          new KkRepoMetrics(registry), true, "");
      MockHttpServletRequest request = new MockHttpServletRequest(item[0], item[1]);
      MockHttpServletResponse response = new MockHttpServletResponse();
      FilterChain chain = (req, resp) -> req.setAttribute(
          RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE,
          repository("hf", RepositoryFormat.HUGGINGFACE, RepositoryType.PROXY));

      filter.doFilter(request, response, chain);

      assertNotNull(registry.find("kkrepo_repository_requests_total")
          .tags("operation", item[2], "status", "200")
          .counter(), item[2]);
    }
  }

  @Test
  void recordsRepositoryRequestWithResolvedRepositoryTags() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(new KkRepoMetrics(registry), true, "");
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/repository/npm-example/@example/client-uri");
    MockHttpServletResponse response = new MockHttpServletResponse();
    response.setContentLength(123);
    FilterChain chain = (req, resp) -> req.setAttribute(
        RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE,
        repository("npm-example", RepositoryFormat.NPM, RepositoryType.GROUP));

    filter.doFilter(request, response, chain);

    var counter = registry.find("kkrepo_repository_requests_total")
        .tags(
            "repo", "npm-example",
            "format", "npm",
            "type", "group",
            "method", "get",
            "operation", "npm_packument",
            "status", "200",
            "outcome", "success")
        .counter();
    assertNotNull(counter);
    assertEquals(1.0, counter.count());
  }

  @Test
  void recordsNpmAuditRequestsSeparatelyFromPublish() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(new KkRepoMetrics(registry), true, "");
    MockHttpServletRequest request = new MockHttpServletRequest(
        "POST", "/repository/npm-example/-/npm/v1/security/advisories/bulk");
    MockHttpServletResponse response = new MockHttpServletResponse();
    FilterChain chain = (req, resp) -> req.setAttribute(
        RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE,
        repository("npm-example", RepositoryFormat.NPM, RepositoryType.GROUP));

    filter.doFilter(request, response, chain);

    var counter = registry.find("kkrepo_repository_requests_total")
        .tags(
            "repo", "npm-example",
            "format", "npm",
            "type", "group",
            "method", "post",
            "operation", "npm_audit",
            "status", "200",
            "outcome", "success")
        .counter();
    assertNotNull(counter);
    assertEquals(1.0, counter.count());
    assertTrue(registry.find("kkrepo_repository_requests_total")
        .tag("operation", "npm_publish")
        .meters()
        .isEmpty());
  }

  @Test
  void recordsLowCardinalitySwiftRegistryOperations() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(
        new KkRepoMetrics(registry), true, "");
    String[][] requests = {
        {"GET", "/repository/swift-group/acme/library", "swift_release_list"},
        {"GET", "/repository/swift-group/acme/library/1.2.3", "swift_release_metadata"},
        {"GET", "/repository/swift-group/acme/library/1.2.3/Package.swift", "swift_manifest"},
        {"GET", "/repository/swift-group/acme/library/1.2.3.zip", "swift_source_archive"},
        {"GET", "/repository/swift-group/identifiers", "swift_identifiers"},
        {"POST", "/repository/swift-group/login", "swift_login"},
        {"PUT", "/repository/swift-hosted/acme/library/1.2.3", "swift_publish"},
        {"PUT", "/repository/swift-hosted/acme/library/1.2.3+linux.zip", "swift_publish"},
    };

    for (String[] item : requests) {
      MockHttpServletRequest request = new MockHttpServletRequest(item[0], item[1]);
      MockHttpServletResponse response = new MockHttpServletResponse();
      RepositoryType type = item[1].contains("swift-hosted")
          ? RepositoryType.HOSTED
          : RepositoryType.GROUP;
      FilterChain chain = (req, resp) -> req.setAttribute(
          RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE,
          repository(type == RepositoryType.HOSTED ? "swift-hosted" : "swift-group",
              RepositoryFormat.SWIFT, type));
      filter.doFilter(request, response, chain);

      var counter = registry.find("kkrepo_repository_requests_total")
          .tags("operation", item[2], "status", "200")
          .counter();
      assertNotNull(counter, item[2]);
      double expectedCount = item[1].endsWith("+linux.zip") ? 2.0 : 1.0;
      assertEquals(expectedCount, counter.count(), item[2]);
    }
  }

  @Test
  void recordsLowCardinalityAnsibleGalaxyOperations() throws Exception {
    String[][] requests = {
        {"GET", "/repository/ansible-group/api/", "ansible_discovery"},
        {"POST", "/repository/ansible-hosted/api/v3/artifacts/collections/", "ansible_publish"},
        {"GET", "/repository/ansible-hosted/api/v3/imports/collections/task-1/", "ansible_import_task"},
        {"GET", "/repository/ansible-group/api/v3/plugin/ansible/content/published/collections/artifacts/"
            + "acme-tools-1.2.3.tar.gz", "ansible_artifact_download"},
        {"PUT", "/repository/ansible-hosted/api/v3/plugin/ansible/content/published/collections/artifacts/"
            + "acme-tools-1.2.3.tar.gz", "ansible_artifact_upload"},
        {"GET", "/repository/ansible-group/api/v3/collections/acme/tools/versions/", "ansible_version_list"},
        {"GET", "/repository/ansible-group/api/v3/collections/acme/tools/versions/1.2.3/",
            "ansible_version_detail"},
        {"GET", "/repository/ansible-group/api/v3/collections/acme/tools/", "ansible_collection"},
        {"GET", "/repository/ansible-group/api/v3/unknown/", "ansible_repository"},
    };

    for (String[] item : requests) {
      SimpleMeterRegistry registry = new SimpleMeterRegistry();
      RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(
          new KkRepoMetrics(registry), true, "");
      MockHttpServletRequest request = new MockHttpServletRequest(item[0], item[1]);
      MockHttpServletResponse response = new MockHttpServletResponse();
      RepositoryType type = item[1].contains("ansible-hosted")
          ? RepositoryType.HOSTED
          : RepositoryType.GROUP;
      FilterChain chain = (req, resp) -> req.setAttribute(
          RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE,
          repository(type == RepositoryType.HOSTED ? "ansible-hosted" : "ansible-group",
              RepositoryFormat.ANSIBLEGALAXY, type));

      filter.doFilter(request, response, chain);

      var counter = registry.find("kkrepo_repository_requests_total")
          .tags("operation", item[2], "status", "200")
          .counter();
      assertNotNull(counter, item[2]);
      assertEquals(1.0, counter.count(), item[2]);
    }
  }

  @Test
  void recordsLowCardinalityCondaOperations() throws Exception {
    String[][] requests = {
        {"GET", "/repository/conda-group/main/linux-64/repodata.json", "conda_repodata"},
        {"GET", "/repository/conda-group/main/noarch/repodata.json.bz2", "conda_repodata"},
        {"GET", "/repository/conda-group/main/noarch/current_repodata.json.zst", "conda_repodata"},
        {"GET", "/repository/conda-group/main/channeldata.json", "conda_channeldata"},
        {"GET", "/repository/conda-group/main/noarch/demo-1.0-0.conda", "conda_package_download"},
        {"PUT", "/repository/conda-hosted/main/noarch/demo-1.0-0.tar.bz2", "conda_package_upload"},
        {"DELETE", "/repository/conda-hosted/main/noarch/demo-1.0-0.conda", "conda_package_delete"},
        {"GET", "/repository/conda-group/main/notices.json", "conda_repository"},
    };

    for (String[] item : requests) {
      SimpleMeterRegistry registry = new SimpleMeterRegistry();
      RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(
          new KkRepoMetrics(registry), true, "");
      MockHttpServletRequest request = new MockHttpServletRequest(item[0], item[1]);
      MockHttpServletResponse response = new MockHttpServletResponse();
      RepositoryType type = item[1].contains("conda-hosted")
          ? RepositoryType.HOSTED
          : RepositoryType.GROUP;
      FilterChain chain = (req, resp) -> req.setAttribute(
          RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE,
          repository(type == RepositoryType.HOSTED ? "conda-hosted" : "conda-group",
              RepositoryFormat.CONDA, type));

      filter.doFilter(request, response, chain);

      assertNotNull(registry.find("kkrepo_repository_requests_total")
          .tags("operation", item[2], "status", "200")
          .counter(), item[2]);
    }
  }

  @Test
  void recordsLowCardinalityConanOperations() throws Exception {
    String[][] requests = {
        {"GET", "/repository/conan-group/v1/ping", "conan_ping"},
        {"GET", "/repository/conan-group/v2/users/authenticate", "conan_authenticate"},
        {"GET", "/repository/conan-group/v2/users/check_credentials", "conan_check_credentials"},
        {"GET", "/repository/conan-group/v2/conans/search", "conan_search"},
        {"GET", "/repository/conan-group/v2/conans/demo/1.0/_/_/revisions",
            "conan_revision_metadata"},
        {"GET", "/repository/conan-group/v2/conans/demo/1.0/_/_/revisions/rrev/files/a",
            "conan_file_download"},
        {"PUT", "/repository/conan-hosted/v2/conans/demo/1.0/_/_/revisions/rrev/files/a",
            "conan_file_upload"},
        {"DELETE", "/repository/conan-hosted/v2/conans/demo/1.0/_/_/revisions/rrev/files/a",
            "conan_revision_delete"},
        {"GET", "/repository/conan-group/v2/conans/demo/1.0/_/_/latest",
            "conan_repository"},
    };

    for (String[] item : requests) {
      SimpleMeterRegistry registry = new SimpleMeterRegistry();
      RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(
          new KkRepoMetrics(registry), true, "");
      MockHttpServletRequest request = new MockHttpServletRequest(item[0], item[1]);
      MockHttpServletResponse response = new MockHttpServletResponse();
      RepositoryType type = item[1].contains("conan-hosted")
          ? RepositoryType.HOSTED : RepositoryType.GROUP;
      FilterChain chain = (req, resp) -> req.setAttribute(
          RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE,
          repository(type == RepositoryType.HOSTED ? "conan-hosted" : "conan-group",
              RepositoryFormat.CONAN, type));

      filter.doFilter(request, response, chain);

      assertNotNull(registry.find("kkrepo_repository_requests_total")
          .tags("operation", item[2], "status", "200")
          .counter(), item[2]);
    }
  }

  @Test
  void recordsSecurityFailuresWhenFilterChainStopsEarly() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(new KkRepoMetrics(registry), true, "");
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/repository/maven-public/com/acme/app/1.0/app.jar");
    MockHttpServletResponse response = new MockHttpServletResponse();
    FilterChain chain = (req, resp) -> {
      req.setAttribute(
          RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE,
          repository("maven-public", RepositoryFormat.MAVEN2, RepositoryType.PROXY));
      ((MockHttpServletResponse) resp).sendError(401);
    };

    filter.doFilter(request, response, chain);

    var counter = registry.find("kkrepo_repository_requests_total")
        .tags(
            "repo", "maven-public",
            "format", "maven2",
            "type", "proxy",
            "method", "get",
            "operation", "maven_artifact",
            "status", "401",
            "outcome", "client_error")
        .counter();
    assertNotNull(counter);
    assertEquals(1.0, counter.count());
  }

  @Test
  void recordsUnknownRepositoryWhenNoRepositoryRecordWasResolved() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(new KkRepoMetrics(registry), true, "404");
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/repository/zwitch");
    MockHttpServletResponse response = new MockHttpServletResponse();
    FilterChain chain = (req, resp) -> ((MockHttpServletResponse) resp).sendError(404);

    filter.doFilter(request, response, chain);

    var counter = registry.find("kkrepo_repository_requests_total")
        .tags(
            "repo", "unknown",
            "format", "unknown",
            "type", "unknown",
            "method", "get",
            "operation", "repository",
            "status", "404",
            "outcome", "client_error")
        .counter();
    assertNotNull(counter);
    assertEquals(1.0, counter.count());
    assertFalse(registry.getMeters().stream()
        .anyMatch(meter -> "zwitch".equals(meter.getId().getTag("repo"))));
  }

  @Test
  void logsNonSuccessRepositoryRequestDetailsWhenEnabled() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(new KkRepoMetrics(registry), true, "");
    MockHttpServletRequest request = new MockHttpServletRequest(
        "GET", "/repository/maven-releases/com/acme/app/1.0/app.jar");
    request.addParameter("classifier", "sources");
    request.addParameter("token", "secret-token");
    request.addHeader("User-Agent", "maven-test");
    MockHttpServletResponse response = new MockHttpServletResponse();
    FilterChain chain = (req, resp) -> {
      req.setAttribute(
          RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE,
          repository("maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED));
      req.setAttribute(
          AuthenticatedSubject.REQUEST_ATTRIBUTE,
          new AuthenticatedSubject("default", "build-user", "local", null, null));
      ((MockHttpServletResponse) resp).sendError(404);
    };

    ListAppender<ILoggingEvent> appender = attachAppender();
    try {
      filter.doFilter(request, response, chain);
    } finally {
      detachAppender(appender);
    }

    assertEquals(1, appender.list.size());
    ILoggingEvent event = appender.list.get(0);
    assertEquals(Level.WARN, event.getLevel());
    String message = event.getFormattedMessage();
    assertTrue(message.contains("status=404"));
    assertTrue(message.contains("method=GET"));
    assertTrue(message.contains("uri=/repository/maven-releases/com/acme/app/1.0/app.jar"));
    assertTrue(message.contains("path=com/acme/app/1.0/app.jar"));
    assertTrue(message.contains("params={classifier=[sources], token=[<redacted>]}"));
    assertTrue(message.contains("repo=maven-releases"));
    assertTrue(message.contains("user=build-user"));
    assertTrue(message.contains("userSource=default"));
    assertTrue(message.contains("userAgent=maven-test"));
    assertFalse(message.contains("secret-token"));
  }

  @Test
  void expectedRefusalsKeepTheirMetricButDoNotWarn() throws Exception {
    for (int status : new int[] {400, 500}) {
      SimpleMeterRegistry registry = new SimpleMeterRegistry();
      RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(
          new KkRepoMetrics(registry), true, "");
      MockHttpServletRequest request = new MockHttpServletRequest(
          "POST", "/repository/npm-group/-/npm/v1/security/advisories/bulk");
      FilterChain chain = (req, resp) -> {
        req.setAttribute(RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE,
            repository("npm-group", RepositoryFormat.NPM, RepositoryType.GROUP));
        req.setAttribute(RepositoryRequestAttributes.EXPECTED_REFUSAL, true);
        ((MockHttpServletResponse) resp).setStatus(status);
      };

      ListAppender<ILoggingEvent> appender = attachAppender();
      try {
        filter.doFilter(request, new MockHttpServletResponse(), chain);
      } finally {
        detachAppender(appender);
      }

      assertEquals(status == 400 ? 0 : 1,
          appender.list.stream().filter(event -> event.getLevel() == Level.WARN).count());
      assertNotNull(registry.find("kkrepo_repository_requests_total")
          .tags("type", "group", "status", Integer.toString(status)).counter());
    }
  }

  @Test
  void auditRefusalsReadLogParametersOnlyWhenDebugIsEnabled() throws Exception {
    var registry = new SimpleMeterRegistry();
    var filter = new RepositoryRequestMetricsFilter(new KkRepoMetrics(registry), true, "");
    var request = new MockHttpServletRequest("POST", "/repository/npm-group/-/npm/v1/security/advisories/bulk") {
      int parameterReads;

      @Override
      public Map<String, String[]> getParameterMap() {
        parameterReads++;
        return super.getParameterMap();
      }
    };
    request.addParameter("token", "secret-token");
    request.setAttribute(RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE,
        repository("npm-group", RepositoryFormat.NPM, RepositoryType.GROUP));
    request.setAttribute(RepositoryRequestAttributes.EXPECTED_REFUSAL, true);
    FilterChain refuse = (req, resp) -> ((MockHttpServletResponse) resp).setStatus(400);

    Logger logger = (Logger) LoggerFactory.getLogger(RepositoryRequestMetricsFilter.class);
    Level previous = logger.getLevel();
    var appender = attachAppender();
    try {
      logger.setLevel(Level.INFO);
      filter.doFilter(request, new MockHttpServletResponse(), refuse);
      assertEquals(0, request.parameterReads);
      assertTrue(appender.list.isEmpty());

      logger.setLevel(Level.DEBUG);
      filter.doFilter(request, new MockHttpServletResponse(), refuse);
    } finally {
      logger.setLevel(previous);
      detachAppender(appender);
    }

    assertEquals(1, request.parameterReads);
    assertEquals(1, appender.list.size());
    var event = appender.list.getFirst();
    assertEquals(Level.DEBUG, event.getLevel());
    assertTrue(event.getFormattedMessage().contains("token=[<redacted>]"));
    assertFalse(event.getFormattedMessage().contains("secret-token"));
    assertEquals(2.0, registry.get("kkrepo_repository_requests_total")
        .tags("operation", "npm_audit", "status", "400").counter().count());
  }

  @Test
  void doesNotParseOrLogMultipartBodiesForNonSuccessRequests() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(
        new KkRepoMetrics(registry), true, "");
    MockHttpServletRequest request = new MockHttpServletRequest(
        "PUT", "/repository/swift-hosted/kkrepo/example/1.0.0") {
      @Override
      public Map<String, String[]> getParameterMap() {
        throw new AssertionError("multipart body must not be parsed for request logging");
      }
    };
    request.setContentType("multipart/form-data; boundary=swift-package-registry");
    MockHttpServletResponse response = new MockHttpServletResponse();
    FilterChain chain = (req, resp) -> {
      req.setAttribute(
          RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE,
          repository("swift-hosted", RepositoryFormat.SWIFT, RepositoryType.HOSTED));
      ((MockHttpServletResponse) resp).sendError(401);
    };

    ListAppender<ILoggingEvent> appender = attachAppender();
    try {
      filter.doFilter(request, response, chain);
    } finally {
      detachAppender(appender);
    }

    assertEquals(1, appender.list.size());
    String message = appender.list.getFirst().getFormattedMessage();
    assertTrue(message.contains("operation=swift_publish"));
    assertTrue(message.contains("params={_multipart=[<omitted>]}"));
  }

  @Test
  void redactsSwiftIdentifiersRepositoryUrlFromFailureLogs() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(
        new KkRepoMetrics(registry), true, "");
    String repositoryUrl =
        "https://github.com/private-owner/private-package?access_token=super-secret";
    MockHttpServletRequest request = new MockHttpServletRequest(
        "GET", "/repository/swift-group/identifiers");
    request.setQueryString("url=" + java.net.URLEncoder.encode(
        repositoryUrl, java.nio.charset.StandardCharsets.UTF_8));
    request.addParameter("url", repositoryUrl);
    MockHttpServletResponse response = new MockHttpServletResponse();
    FilterChain chain = (req, resp) -> {
      req.setAttribute(
          RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE,
          repository("swift-group", RepositoryFormat.SWIFT, RepositoryType.GROUP));
      ((MockHttpServletResponse) resp).sendError(404);
    };

    ListAppender<ILoggingEvent> appender = attachAppender();
    try {
      filter.doFilter(request, response, chain);
    } finally {
      detachAppender(appender);
    }

    assertEquals(1, appender.list.size());
    String message = appender.list.getFirst().getFormattedMessage();
    assertTrue(message.contains("operation=swift_identifiers"));
    assertTrue(message.contains("uri=/repository/swift-group/identifiers"));
    assertTrue(message.contains("params={url=[<redacted>]}"));
    assertFalse(message.contains("private-owner"));
    assertFalse(message.contains("private-package"));
    assertFalse(message.contains("super-secret"));
  }

  @Test
  void redactsSwiftIdentifiersRepositoryUrlFromEncodedFailureLogs() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(
        new KkRepoMetrics(registry), true, "");
    String repositoryUrl = "https://token@github.com/private-owner/private-package";
    MockHttpServletRequest request = new MockHttpServletRequest(
        "GET", "/repository/swift-group/%69dentifiers");
    request.setQueryString("url=" + java.net.URLEncoder.encode(
        repositoryUrl, java.nio.charset.StandardCharsets.UTF_8));
    request.addParameter("url", repositoryUrl);
    MockHttpServletResponse response = new MockHttpServletResponse();
    FilterChain chain = (req, resp) -> {
      req.setAttribute(
          RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE,
          repository("swift-group", RepositoryFormat.SWIFT, RepositoryType.GROUP));
      ((MockHttpServletResponse) resp).sendError(404);
    };

    ListAppender<ILoggingEvent> appender = attachAppender();
    try {
      filter.doFilter(request, response, chain);
    } finally {
      detachAppender(appender);
    }

    assertEquals(1, appender.list.size());
    String message = appender.list.getFirst().getFormattedMessage();
    assertTrue(message.contains("operation=swift_identifiers"));
    assertTrue(message.contains("params={url=[<redacted>]}"));
    assertFalse(message.contains("private-owner"));
    assertFalse(message.contains("private-package"));
    assertFalse(message.contains("token@"));
  }

  @Test
  void stripsTerraformUrlTokenBeforeOperationMetricsAndFailureLogs() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(new KkRepoMetrics(registry), true, "");
    String token = "GenericToken.super-secret-value";
    String canonical = "v1/providers/kkrepo/fixture/versions";
    MockHttpServletRequest request = new MockHttpServletRequest(
        "GET", "/repository/terraform-group/v1/providers/" + token + "/kkrepo/fixture/versions");
    MockHttpServletResponse response = new MockHttpServletResponse();
    FilterChain chain = (req, resp) -> {
      req.setAttribute(
          RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE,
          repository("terraform-group", RepositoryFormat.TERRAFORM, RepositoryType.GROUP));
      req.setAttribute(RepositorySecurityFilter.NORMALIZED_REPOSITORY_PATH_ATTRIBUTE, canonical);
      ((MockHttpServletResponse) resp).sendError(404);
    };

    ListAppender<ILoggingEvent> appender = attachAppender();
    try {
      filter.doFilter(request, response, chain);
    } finally {
      detachAppender(appender);
    }

    var counter = registry.find("kkrepo_repository_requests_total")
        .tags("operation", "terraform_provider_versions", "status", "404")
        .counter();
    assertNotNull(counter);
    String message = appender.list.get(0).getFormattedMessage();
    assertTrue(message.contains("uri=/repository/terraform-group/" + canonical));
    assertTrue(message.contains("path=" + canonical));
    assertFalse(message.contains(token));
  }

  @Test
  void redactsUncanonicalizedTerraformPathsFromFailureLogs() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(
        new KkRepoMetrics(registry), true, "");
    String token = "GenericToken.super-secret-value";
    MockHttpServletRequest request = new MockHttpServletRequest(
        "GET", "/repository/terraform-group/v1/modules/" + token + "/bad");
    MockHttpServletResponse response = new MockHttpServletResponse();
    FilterChain chain = (req, resp) -> {
      req.setAttribute(
          RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE,
          repository("terraform-group", RepositoryFormat.TERRAFORM, RepositoryType.GROUP));
      ((MockHttpServletResponse) resp).sendError(404);
    };

    ListAppender<ILoggingEvent> appender = attachAppender();
    try {
      filter.doFilter(request, response, chain);
    } finally {
      detachAppender(appender);
    }

    String message = appender.list.get(0).getFormattedMessage();
    assertTrue(message.contains("path=<redacted-terraform-path>"));
    assertFalse(message.contains(token));
  }

  @Test
  void stripsTerraformUrlTokenFromMissingRepositoryFailureLogs() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(
        new KkRepoMetrics(registry), true, "");
    String token = "GenericToken.missing-repository-secret";
    String canonical = "v1/providers/kkrepo/fixture/versions";
    MockHttpServletRequest request = new MockHttpServletRequest(
        "GET", "/repository/deleted/v1/providers/" + token + "/kkrepo/fixture/versions");
    MockHttpServletResponse response = new MockHttpServletResponse();
    FilterChain chain = (req, resp) -> ((MockHttpServletResponse) resp).sendError(404);

    ListAppender<ILoggingEvent> appender = attachAppender();
    try {
      filter.doFilter(request, response, chain);
    } finally {
      detachAppender(appender);
    }

    String message = appender.list.get(0).getFormattedMessage();
    assertTrue(message.contains("uri=/repository/deleted/" + canonical));
    assertTrue(message.contains("path=" + canonical));
    assertFalse(message.contains(token));
  }

  @Test
  void stripsTerraformUrlTokenFromWrongFormatRepositoryFailureLogs() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(
        new KkRepoMetrics(registry), true, "");
    String token = "GenericToken.raw-repository-secret";
    String canonical = "v1/modules/acme/network/aws/versions";
    MockHttpServletRequest request = new MockHttpServletRequest(
        "GET", "/repository/raw/v1/modules/" + token + "/acme/network/aws/versions");
    MockHttpServletResponse response = new MockHttpServletResponse();
    FilterChain chain = (req, resp) -> {
      req.setAttribute(
          RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE,
          repository("raw", RepositoryFormat.RAW, RepositoryType.HOSTED));
      ((MockHttpServletResponse) resp).sendError(404);
    };

    ListAppender<ILoggingEvent> appender = attachAppender();
    try {
      filter.doFilter(request, response, chain);
    } finally {
      detachAppender(appender);
    }

    String message = appender.list.get(0).getFormattedMessage();
    assertTrue(message.contains("uri=/repository/raw/" + canonical));
    assertTrue(message.contains("path=" + canonical));
    assertFalse(message.contains(token));
  }

  @Test
  void doesNotLogNonSuccessRepositoryRequestDetailsWhenDisabled() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(new KkRepoMetrics(registry), false, "404");
    MockHttpServletRequest request = new MockHttpServletRequest(
        "GET", "/repository/maven-releases/com/acme/app/1.0/app.jar");
    MockHttpServletResponse response = new MockHttpServletResponse();
    FilterChain chain = (req, resp) -> ((MockHttpServletResponse) resp).sendError(404);

    ListAppender<ILoggingEvent> appender = attachAppender();
    try {
      filter.doFilter(request, response, chain);
    } finally {
      detachAppender(appender);
    }

    assertTrue(appender.list.isEmpty());
  }

  @Test
  void doesNotLogExcludedNonSuccessRepositoryStatusWhenEnabled() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(new KkRepoMetrics(registry), true, "401, 404");
    MockHttpServletRequest request = new MockHttpServletRequest(
        "GET", "/repository/maven-releases/com/acme/app/1.0/app.jar");
    MockHttpServletResponse response = new MockHttpServletResponse();
    FilterChain chain = (req, resp) -> ((MockHttpServletResponse) resp).sendError(404);

    ListAppender<ILoggingEvent> appender = attachAppender();
    try {
      filter.doFilter(request, response, chain);
    } finally {
      detachAppender(appender);
    }

    assertTrue(appender.list.isEmpty());
  }

  @Test
  void doesNotLogDefaultExcludedNonSuccessRepositoryStatusWhenEnabled() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RepositoryRequestMetricsFilter filter = new RepositoryRequestMetricsFilter(new KkRepoMetrics(registry), true, "477,488");
    MockHttpServletRequest request = new MockHttpServletRequest(
        "GET", "/repository/maven-releases/com/acme/app/1.0/app.jar");
    MockHttpServletResponse response = new MockHttpServletResponse();
    FilterChain chain = (req, resp) -> ((MockHttpServletResponse) resp).setStatus(477);

    ListAppender<ILoggingEvent> appender = attachAppender();
    try {
      filter.doFilter(request, response, chain);
    } finally {
      detachAppender(appender);
    }

    assertTrue(appender.list.isEmpty());
  }

  private static ListAppender<ILoggingEvent> attachAppender() {
    Logger logger = (Logger) LoggerFactory.getLogger(RepositoryRequestMetricsFilter.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    return appender;
  }

  private static void detachAppender(ListAppender<ILoggingEvent> appender) {
    Logger logger = (Logger) LoggerFactory.getLogger(RepositoryRequestMetricsFilter.class);
    logger.detachAppender(appender);
  }

  private static RepositoryRecord repository(String name, RepositoryFormat format, RepositoryType type) {
    return new RepositoryRecord(
        1L,
        name,
        format,
        type,
        format.name().toLowerCase() + "-" + type.name().toLowerCase(),
        true,
        1L,
        null,
        null,
        null,
        null,
        null,
        true,
        Map.of());
  }
}
