package com.github.klboke.kkrepo.server.architecture;

import static com.github.klboke.kkrepo.server.architecture.ProjectClasses.ALL_PROJECT_CLASSES;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.server.AdminUiController;
import com.github.klboke.kkrepo.plugin.api.FormatId;
import com.github.klboke.kkrepo.plugin.api.RepositoryProtocolHandler;
import com.github.klboke.kkrepo.plugin.gitlfs.GitLfsProtocolPlugin;
import com.github.klboke.kkrepo.plugin.loader.LoadedPlugins;
import com.github.klboke.kkrepo.plugin.loader.PluginLoader;
import com.github.klboke.kkrepo.plugin.loader.PluginRuntime;
import com.github.klboke.kkrepo.server.BlobStoreDeletionService;
import com.github.klboke.kkrepo.server.BlobStoresController;
import com.github.klboke.kkrepo.server.InternalStatusController;
import com.github.klboke.kkrepo.server.KkRepoApplication;
import com.github.klboke.kkrepo.server.RepositoryProtocolController;
import com.github.klboke.kkrepo.server.alpine.AlpineRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.alpine.AlpineService;
import com.github.klboke.kkrepo.server.ansible.AnsibleGalaxyErrorAdvice;
import com.github.klboke.kkrepo.server.ansible.AnsibleGalaxyRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.ansible.AnsibleGalaxyService;
import com.github.klboke.kkrepo.server.apt.AptRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.apt.AptService;
import com.github.klboke.kkrepo.server.blob.RepositoryClientAbortFilter;
import com.github.klboke.kkrepo.server.browse.BrowseAssetDetailService;
import com.github.klboke.kkrepo.server.browse.BrowseController;
import com.github.klboke.kkrepo.server.browse.BrowseDirectoryDeletionService;
import com.github.klboke.kkrepo.server.browse.ComponentSearchController;
import com.github.klboke.kkrepo.server.browse.DeletionSubjectResolver;
import com.github.klboke.kkrepo.server.browse.RepositoryContentDeletionService;
import com.github.klboke.kkrepo.server.browse.RepositoryHtmlListingService;
import com.github.klboke.kkrepo.server.cargo.CargoErrorAdvice;
import com.github.klboke.kkrepo.server.cargo.CargoHostedService;
import com.github.klboke.kkrepo.server.catalog.BrowseAssetVisibility;
import com.github.klboke.kkrepo.server.catalog.RepositoryCatalogCache;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands;
import com.github.klboke.kkrepo.server.catalog.RepositoryQueries;
import com.github.klboke.kkrepo.server.catalog.RepositoryView;
import com.github.klboke.kkrepo.server.cleanup.CleanupExecutionService;
import com.github.klboke.kkrepo.server.cleanup.CleanupManagementController;
import com.github.klboke.kkrepo.server.cleanup.CleanupPolicyService;
import com.github.klboke.kkrepo.server.cleanup.CleanupQuartzConfiguration;
import com.github.klboke.kkrepo.server.cleanup.CleanupQuartzJob;
import com.github.klboke.kkrepo.server.cleanup.CleanupRepositoryContentDeletionService;
import com.github.klboke.kkrepo.server.cleanup.CleanupRunService;
import com.github.klboke.kkrepo.server.cleanup.CleanupSubjectScanner;
import com.github.klboke.kkrepo.server.composer.ComposerHostedService;
import com.github.klboke.kkrepo.server.conan.ConanAuthService;
import com.github.klboke.kkrepo.server.conan.ConanErrorAdvice;
import com.github.klboke.kkrepo.server.conan.ConanRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.conan.ConanService;
import com.github.klboke.kkrepo.server.conda.CondaRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.conda.CondaService;
import com.github.klboke.kkrepo.server.docker.DockerAuthService;
import com.github.klboke.kkrepo.server.docker.DockerConnectorConfiguration;
import com.github.klboke.kkrepo.server.docker.DockerManifestStore;
import com.github.klboke.kkrepo.server.docker.DockerOperationsController;
import com.github.klboke.kkrepo.server.docker.DockerRegistryController;
import com.github.klboke.kkrepo.server.gitlfs.GitLfsHostedService;
import com.github.klboke.kkrepo.server.goartifact.GoHostedService;
import com.github.klboke.kkrepo.server.helm.HelmHostedService;
import com.github.klboke.kkrepo.server.huggingface.HuggingFaceService;
import com.github.klboke.kkrepo.server.management.NexusAssetController;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService;
import com.github.klboke.kkrepo.server.maven.MavenGroupService;
import com.github.klboke.kkrepo.server.maven.MavenHostedService;
import com.github.klboke.kkrepo.server.maven.MavenProxyService;
import com.github.klboke.kkrepo.server.maven.MavenSnapshotBackfillWorker;
import com.github.klboke.kkrepo.server.maven.MetadataRebuildWorker;
import com.github.klboke.kkrepo.server.metrics.RepositoryRequestMetricsFilter;
import com.github.klboke.kkrepo.server.migration.NexusMigrationController;
import com.github.klboke.kkrepo.server.nativeimage.LdapRuntimeHints;
import com.github.klboke.kkrepo.server.nativeimage.QuartzRuntimeHints;
import com.github.klboke.kkrepo.server.nativeimage.SecurityJsonRuntimeHints;
import com.github.klboke.kkrepo.server.nativeimage.SecuritySessionRuntimeHints;
import com.github.klboke.kkrepo.server.npm.NpmErrorAdvice;
import com.github.klboke.kkrepo.server.npm.NpmHostedService;
import com.github.klboke.kkrepo.server.nuget.NugetService;
import com.github.klboke.kkrepo.server.offload.DownloadOffload;
import com.github.klboke.kkrepo.server.offload.DownloadOffloadController;
import com.github.klboke.kkrepo.server.ohpm.OhpmHostedService;
import com.github.klboke.kkrepo.server.pub.PubErrorAdvice;
import com.github.klboke.kkrepo.server.pub.PubHostedService;
import com.github.klboke.kkrepo.server.pypi.PypiHostedService;
import com.github.klboke.kkrepo.server.plugin.PluginConfiguration;
import com.github.klboke.kkrepo.server.plugin.PluginRuntimeHints;
import com.github.klboke.kkrepo.server.r.RRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.r.RService;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.repositories.RepositoriesController;
import com.github.klboke.kkrepo.server.repositories.RepositoryService;
import com.github.klboke.kkrepo.server.routing.RepositoryErrorAdvice;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolDispatcher;
import com.github.klboke.kkrepo.server.routing.LegacyRepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.PluginProtocolDispatcher;
import com.github.klboke.kkrepo.server.routing.PluginRepositoryContext;
import com.github.klboke.kkrepo.server.routing.alpine.AlpineProtocolHandler;
import com.github.klboke.kkrepo.server.routing.ansible.AnsibleGalaxyProtocolHandler;
import com.github.klboke.kkrepo.server.routing.apt.AptProtocolHandler;
import com.github.klboke.kkrepo.server.routing.cargo.CargoProtocolHandler;
import com.github.klboke.kkrepo.server.routing.composer.ComposerProtocolHandler;
import com.github.klboke.kkrepo.server.routing.conan.ConanProtocolHandler;
import com.github.klboke.kkrepo.server.routing.conda.CondaProtocolHandler;
import com.github.klboke.kkrepo.server.routing.docker.DockerRepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.gitlfs.ServerGitLfsHostOperations;
import com.github.klboke.kkrepo.server.routing.go.GoProtocolHandler;
import com.github.klboke.kkrepo.server.routing.helm.HelmChartUploadProtocolHandler;
import com.github.klboke.kkrepo.server.routing.helm.HelmProtocolHandler;
import com.github.klboke.kkrepo.server.routing.huggingface.HuggingFaceProtocolHandler;
import com.github.klboke.kkrepo.server.routing.maven.MavenProtocolHandler;
import com.github.klboke.kkrepo.server.routing.npm.NpmProtocolHandler;
import com.github.klboke.kkrepo.server.routing.nuget.NugetProtocolHandler;
import com.github.klboke.kkrepo.server.routing.ohpm.OhpmProtocolHandler;
import com.github.klboke.kkrepo.server.routing.pub.PubProtocolHandler;
import com.github.klboke.kkrepo.server.routing.pypi.PypiErrorAdvice;
import com.github.klboke.kkrepo.server.routing.pypi.PypiProtocolHandler;
import com.github.klboke.kkrepo.server.routing.pypi.PypiRepositoryController;
import com.github.klboke.kkrepo.server.routing.r.RProtocolHandler;
import com.github.klboke.kkrepo.server.routing.raw.RawProtocolHandler;
import com.github.klboke.kkrepo.server.routing.rubygems.RubygemsProtocolHandler;
import com.github.klboke.kkrepo.server.routing.swift.SwiftProtocolHandler;
import com.github.klboke.kkrepo.server.routing.terraform.TerraformProtocolHandler;
import com.github.klboke.kkrepo.server.routing.yum.YumProtocolHandler;
import com.github.klboke.kkrepo.server.routingrules.RepositoryRoutingPolicy;
import com.github.klboke.kkrepo.server.routingrules.RoutingRuleController;
import com.github.klboke.kkrepo.server.routingrules.RoutingRuleService;
import com.github.klboke.kkrepo.server.rubygems.RubygemsService;
import com.github.klboke.kkrepo.server.runtime.MigrationSourceMetadata;
import com.github.klboke.kkrepo.server.runtime.OciReadPolicy;
import com.github.klboke.kkrepo.server.runtime.PackageRepository;
import com.github.klboke.kkrepo.server.runtime.PublicationPoll;
import com.github.klboke.kkrepo.server.runtime.RepositoryDispatchPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryGroupPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.security.ApiKeyRotatedEvent;
import com.github.klboke.kkrepo.server.security.ConanBearerAuthentication;
import com.github.klboke.kkrepo.server.security.GitLfsAuthorization;
import com.github.klboke.kkrepo.server.security.ManagementPermissionCheck;
import com.github.klboke.kkrepo.server.security.NexusSecurityRestController;
import com.github.klboke.kkrepo.server.security.NpmTokenOperations;
import com.github.klboke.kkrepo.server.security.NpmTokenService;
import com.github.klboke.kkrepo.server.security.OhpmAuthentication;
import com.github.klboke.kkrepo.server.security.OhpmAuthorization;
import com.github.klboke.kkrepo.server.security.OhpmLoginTokenPolicy;
import com.github.klboke.kkrepo.server.security.RepositorySecurityFilter;
import com.github.klboke.kkrepo.server.security.RepositorySessionAuthentication;
import com.github.klboke.kkrepo.server.security.SecurityAuthenticationService;
import com.github.klboke.kkrepo.server.security.SecurityManagementFilter;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import com.github.klboke.kkrepo.server.security.StoredSubjectAuthenticator;
import com.github.klboke.kkrepo.server.securityscan.ArtifactDownloadPolicy;
import com.github.klboke.kkrepo.server.securityscan.HttpSecurityScannerAdapter.ScannerRuntimeHints;
import com.github.klboke.kkrepo.server.securityscan.HttpSecurityScannerAdapter;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementController;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanTaskWorker;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanningConfiguration;
import com.github.klboke.kkrepo.server.settings.UiSettingsController;
import com.github.klboke.kkrepo.server.statistics.StorageStatisticsService;
import com.github.klboke.kkrepo.server.statistics.StorageUsageResponse;
import com.github.klboke.kkrepo.server.swift.SwiftErrorAdvice;
import com.github.klboke.kkrepo.server.swift.SwiftService;
import com.github.klboke.kkrepo.server.terraform.TerraformService;
import com.github.klboke.kkrepo.server.upload.ComponentUploadController;
import com.github.klboke.kkrepo.server.upload.ComponentUploadErrorAdvice;
import com.github.klboke.kkrepo.server.upload.ComponentUploadService;
import com.github.klboke.kkrepo.server.upload.UploadDefinition;
import com.github.klboke.kkrepo.server.version.VersionUpdateController;
import com.github.klboke.kkrepo.server.yum.YumService;
import com.tngtech.archunit.lang.ArchRule;
import java.security.CodeSource;
import java.util.HashSet;
import java.util.List;
import org.junit.jupiter.api.Test;

class RepositoryRoutingArchitectureTest {
  @Test
  void importsTheServerAndEveryRuntimeFromSeparateBuildOutputs() {
    // Check both reactor class directories and packaged JARs without relying on their filenames.
    var modules = List.of(
        List.of(KkRepoApplication.class, PluginConfiguration.class, PluginRuntimeHints.class),
        List.of(AdminUiController.class, InternalStatusController.class, UiSettingsController.class,
            VersionUpdateController.class),
        List.of(BlobStoresController.class, BlobStoreDeletionService.class, DownloadOffloadController.class,
            DownloadOffload.class, RepositoryRequestMetricsFilter.class, RepositoryClientAbortFilter.class),
        List.of(ComponentUploadService.class, ComponentUploadController.class, ComponentUploadErrorAdvice.class,
            UploadDefinition.class),
        List.of(SecurityScanManagementController.class, SecurityScanManagementService.class,
            ArtifactDownloadPolicy.class, SecurityScanTaskWorker.class, SecurityScanningConfiguration.class,
            HttpSecurityScannerAdapter.class, ScannerRuntimeHints.class),
        List.of(CleanupManagementController.class, CleanupPolicyService.class, CleanupRunService.class,
            CleanupExecutionService.class, CleanupSubjectScanner.class,
            CleanupRepositoryContentDeletionService.class, CleanupQuartzConfiguration.class,
            CleanupQuartzJob.class, QuartzRuntimeHints.class),
        List.of(BrowseController.class, BrowseAssetDetailService.class, ComponentSearchController.class,
            BrowseDirectoryDeletionService.class, RepositoryHtmlListingService.class,
            DeletionSubjectResolver.class, RepositoryContentDeletionService.class, NexusAssetController.class,
            NexusAssetManagementService.class),
        List.of(NexusMigrationController.class),
        List.of(RepositoryProtocolController.class, RepositoryProtocolDispatcher.class, RepositoryErrorAdvice.class,
            RepositoryDispatchPolicy.class, RepositoryRuntime.class, LegacyRepositoryProtocolHandler.class,
            MigrationSourceMetadata.class, PublicationPoll.class, PackageRepository.class, RepositoryGroupPolicy.class,
            ApiKeyRotatedEvent.class, ConanBearerAuthentication.class, StoredSubjectAuthenticator.class,
            RepositorySessionAuthentication.class, ManagementPermissionCheck.class, OciReadPolicy.class,
            OhpmAuthentication.class, OhpmAuthorization.class, GitLfsAuthorization.class,
            OhpmLoginTokenPolicy.class, NpmTokenOperations.class, PluginProtocolDispatcher.class,
            PluginRepositoryContext.class),
        List.of(FormatId.class, RepositoryProtocolHandler.class),
        List.of(LoadedPlugins.class, PluginLoader.class, PluginRuntime.class),
        List.of(GitLfsProtocolPlugin.class),
        List.of(SecurityManagementService.class, SecurityAuthenticationService.class,
            SecurityManagementFilter.class, RepositorySecurityFilter.class, NpmTokenService.class,
            NexusSecurityRestController.class, SecuritySessionRuntimeHints.class,
            LdapRuntimeHints.class, SecurityJsonRuntimeHints.class),
        List.of(AptService.class, AptProtocolHandler.class, AptRepositoryDataMigrationWriter.class),
        List.of(AlpineService.class, AlpineProtocolHandler.class, AlpineRepositoryDataMigrationWriter.class),
        List.of(RService.class, RProtocolHandler.class, RRepositoryDataMigrationWriter.class),
        List.of(RepositoryCatalogCache.class, RepositoryQueries.class, RepositoryView.class,
            RepositoryCommands.class, BrowseAssetVisibility.class,
            StorageUsageResponse.class, StorageStatisticsService.class),
        List.of(RepositoriesController.class, RepositoryService.class, RepositoryRoutingPolicy.class,
            RoutingRuleService.class, RoutingRuleController.class),
        List.of(DockerRegistryController.class, DockerConnectorConfiguration.class,
            DockerAuthService.class, DockerManifestStore.class, DockerOperationsController.class,
            DockerRepositoryProtocolHandler.class),
        List.of(MavenHostedService.class, MavenGroupService.class, MavenProxyService.class,
            MavenProtocolHandler.class, MavenSnapshotBackfillWorker.class, MetadataRebuildWorker.class),
        List.of(ConanService.class, ConanAuthService.class, ConanProtocolHandler.class, ConanErrorAdvice.class,
            ConanRepositoryDataMigrationWriter.class),
        List.of(CondaService.class, CondaProtocolHandler.class, CondaRepositoryDataMigrationWriter.class),
        List.of(AnsibleGalaxyService.class, AnsibleGalaxyProtocolHandler.class, AnsibleGalaxyErrorAdvice.class,
            AnsibleGalaxyRepositoryDataMigrationWriter.class),
        List.of(RawHostedService.class, RawProtocolHandler.class),
        List.of(NugetService.class, NugetProtocolHandler.class),
        List.of(RubygemsService.class, RubygemsProtocolHandler.class),
        List.of(YumService.class, YumProtocolHandler.class),
        List.of(GitLfsHostedService.class, ServerGitLfsHostOperations.class),
        List.of(OhpmHostedService.class, OhpmProtocolHandler.class),
        List.of(HelmHostedService.class, HelmProtocolHandler.class, HelmChartUploadProtocolHandler.class),
        List.of(PypiHostedService.class, PypiProtocolHandler.class, PypiErrorAdvice.class,
            PypiRepositoryController.class),
        List.of(NpmHostedService.class, NpmProtocolHandler.class, NpmErrorAdvice.class),
        List.of(CargoHostedService.class, CargoProtocolHandler.class, CargoErrorAdvice.class),
        List.of(PubHostedService.class, PubProtocolHandler.class, PubErrorAdvice.class),
        List.of(ComposerHostedService.class, ComposerProtocolHandler.class),
        List.of(GoHostedService.class, GoProtocolHandler.class),
        List.of(TerraformService.class, TerraformProtocolHandler.class),
        List.of(SwiftService.class, SwiftProtocolHandler.class, SwiftErrorAdvice.class),
        List.of(HuggingFaceService.class, HuggingFaceProtocolHandler.class));
    var outputs = new HashSet<CodeSource>();
    for (var module : modules) {
      var source = module.getFirst().getProtectionDomain().getCodeSource();
      assertTrue(outputs.add(source), () -> "Expected a separate module for " + module);
      for (var type : module) {
        assertTrue(ALL_PROJECT_CLASSES.contain(type), type::getName);
        assertEquals(source, type.getProtectionDomain().getCodeSource(), type::getName);
      }
    }
  }

  @Test
  void repositoryProtocolControllerDependsOnlyOnTheRoutingBoundary() {
    ArchRule rule = classes()
        .that().haveFullyQualifiedName(RepositoryProtocolController.class.getName())
        .should().onlyDependOnClassesThat().resideInAnyPackage(
            "java..",
            "jakarta.servlet..",
            "org.springframework..",
            "com.github.klboke.kkrepo.server",
            "com.github.klboke.kkrepo.server.routing");

    rule.check(ALL_PROJECT_CLASSES);
  }

  @Test
  void protocolRuntimeServicesDoNotReferenceTheRoutingLayer() {
    ArchRule rule = noClasses()
        .that().resideInAnyPackage(
            "..server.alpine..",
            "..server.ansible..",
            "..server.apt..",
            "..server.cargo..",
            "..server.composer..",
            "..server.conda..",
            "..server.conan..",
            "..server.docker..",
            "..server.gitlfs..",
            "..server.goartifact..",
            "..server.helm..",
            "..server.huggingface..",
            "..server.maven..",
            "..server.npm..",
            "..server.nuget..",
            "..server.ohpm..",
            "..server.pub..",
            "..server.pypi..",
            "..server.r..",
            "..server.raw..",
            "..server.rubygems..",
            "..server.swift..",
            "..server.terraform..",
            "..server.yum..")
        .should().dependOnClassesThat().resideInAnyPackage("..server.routing..");

    rule.check(ALL_PROJECT_CLASSES);
  }

  @Test
  void protocolModulesDoNotReferenceTheServerModule() {
    ArchRule rule = noClasses()
        .that().resideInAnyPackage("..protocol..")
        .should().dependOnClassesThat().resideInAnyPackage("..server..");

    rule.check(ALL_PROJECT_CLASSES);
  }

  @Test
  void routeHandlersStayInsideTheRoutingLayer() {
    ArchRule rule = classes()
        .that().implement(LegacyRepositoryProtocolHandler.class)
        .should().resideInAPackage("..server.routing..");

    rule.check(ALL_PROJECT_CLASSES);
  }

  @Test
  void pluginApiStaysFrameworkAgnostic() {
    ArchRule rule = noClasses()
        .that().resideInAPackage("com.github.klboke.kkrepo.plugin.api..")
        .should().dependOnClassesThat().resideInAnyPackage(
            "org.springframework..",
            "jakarta.servlet..",
            "javax.servlet..",
            "java.sql..",
            "jakarta.persistence..",
            "org.quartz..",
            "com.github.klboke.kkrepo.server..",
            "com.github.klboke.kkrepo.plugin.loader..");

    rule.check(ALL_PROJECT_CLASSES);
  }

  @Test
  void gitLfsProtocolPluginStaysFrameworkAgnostic() {
    ArchRule rule = noClasses()
        .that().resideInAnyPackage(
            "com.github.klboke.kkrepo.plugin.gitlfs..",
            "com.github.klboke.kkrepo.protocol.gitlfs..")
        .should().dependOnClassesThat().resideInAnyPackage(
            "org.springframework..",
            "jakarta.servlet..",
            "javax.servlet..",
            "java.sql..",
            "com.github.klboke.kkrepo.server..",
            "com.github.klboke.kkrepo.persistence..",
            "com.github.klboke.kkrepo.plugin.loader..");

    rule.check(ALL_PROJECT_CLASSES);
  }
}
