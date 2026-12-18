package com.github.klboke.kkrepo.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.server.alpine.AlpineService;
import com.github.klboke.kkrepo.server.ansible.AnsibleGalaxyMultipartReader;
import com.github.klboke.kkrepo.server.ansible.AnsibleGalaxyService;
import com.github.klboke.kkrepo.server.apt.AptService;
import com.github.klboke.kkrepo.server.cargo.CargoHostedService;
import com.github.klboke.kkrepo.server.composer.ComposerHostedService;
import com.github.klboke.kkrepo.server.conan.ConanService;
import com.github.klboke.kkrepo.server.conda.CondaService;
import com.github.klboke.kkrepo.server.goartifact.GoGroupService;
import com.github.klboke.kkrepo.server.goartifact.GoHostedService;
import com.github.klboke.kkrepo.server.goartifact.GoProxyService;
import com.github.klboke.kkrepo.server.helm.HelmHostedService;
import com.github.klboke.kkrepo.server.maven.MavenHostedService;
import com.github.klboke.kkrepo.server.npm.NpmGroupService;
import com.github.klboke.kkrepo.server.npm.NpmHostedService;
import com.github.klboke.kkrepo.server.npm.NpmProxyService;
import com.github.klboke.kkrepo.server.npm.NpmSearchService;
import com.github.klboke.kkrepo.server.security.NpmTokenOperations;
import com.github.klboke.kkrepo.server.pub.PubGroupService;
import com.github.klboke.kkrepo.server.pub.PubHostedService;
import com.github.klboke.kkrepo.server.pypi.PypiHostedService;
import com.github.klboke.kkrepo.server.pypi.PypiProxyService;
import com.github.klboke.kkrepo.server.r.RService;
import com.github.klboke.kkrepo.server.raw.RawGroupService;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.raw.RawProxyService;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolDispatcher;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.routing.alpine.AlpineProtocolHandler;
import com.github.klboke.kkrepo.server.routing.ansible.AnsibleGalaxyProtocolHandler;
import com.github.klboke.kkrepo.server.routing.apt.AptProtocolHandler;
import com.github.klboke.kkrepo.server.routing.cargo.CargoProtocolHandler;
import com.github.klboke.kkrepo.server.routing.composer.ComposerProtocolHandler;
import com.github.klboke.kkrepo.server.routing.conan.ConanProtocolHandler;
import com.github.klboke.kkrepo.server.routing.conda.CondaProtocolHandler;
import com.github.klboke.kkrepo.server.routing.docker.DockerRepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.go.GoProtocolHandler;
import com.github.klboke.kkrepo.server.routing.helm.HelmChartUploadProtocolHandler;
import com.github.klboke.kkrepo.server.routing.helm.HelmProtocolHandler;
import com.github.klboke.kkrepo.server.routing.maven.MavenProtocolHandler;
import com.github.klboke.kkrepo.server.routing.npm.NpmProtocolHandler;
import com.github.klboke.kkrepo.server.routing.pub.PubProtocolHandler;
import com.github.klboke.kkrepo.server.routing.pypi.PypiProtocolHandler;
import com.github.klboke.kkrepo.server.routing.r.RProtocolHandler;
import com.github.klboke.kkrepo.server.routing.raw.RawProtocolHandler;
import com.github.klboke.kkrepo.server.routing.swift.SwiftProtocolHandler;
import com.github.klboke.kkrepo.server.routing.terraform.TerraformProtocolHandler;
import com.github.klboke.kkrepo.server.routing.yum.YumProtocolHandler;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import com.github.klboke.kkrepo.server.swift.SwiftService;
import com.github.klboke.kkrepo.server.terraform.TerraformService;
import com.github.klboke.kkrepo.server.yum.YumService;
import java.util.List;
import java.util.function.Consumer;

/** Keeps focused legacy routing tests readable while production controllers stay protocol-free. */
public final class RepositoryProtocolControllerTestSupport extends RepositoryProtocolController {
  private final RepositoryProtocolDispatcher dispatcher;
  private final PubProtocolHandler pub;

  private RepositoryProtocolControllerTestSupport(
      RepositoryProtocolDispatcher dispatcher, PubProtocolHandler pub) {
    super(dispatcher);
    this.dispatcher = dispatcher;
    this.pub = pub;
  }

  public static RepositoryProtocolControllerTestSupport controller(
      RepositoryRuntimeRegistry runtimes, ForwardedHeaderPolicy headers) {
    return controller(runtimes, headers, services -> {});
  }

  public static RepositoryProtocolControllerTestSupport controller(
      RepositoryRuntimeRegistry runtimes, ForwardedHeaderPolicy headers, Consumer<Services> configure) {
    Services services = new Services();
    configure.accept(services);
    var http = new RepositoryRouteSupport(headers, null);
    var raw = new RawProtocolHandler(services.rawHosted, services.rawProxy, services.rawGroup, http);
    var helm = new HelmProtocolHandler(services.helmHosted, null, null, http);
    var charts = new HelmChartUploadProtocolHandler(services.helmHosted);
    var pypi = new PypiProtocolHandler(services.pypiHosted, services.pypiProxy, null,
        (repository, path) -> java.util.Optional.empty(), http);
    var yum = new YumProtocolHandler(services.yum, http);
    var npm = new NpmProtocolHandler(services.npmHosted, services.npmProxy, services.npmGroup,
        services.npmSearch, services.npmToken, new ObjectMapper(), http);
    var cargo = new CargoProtocolHandler(services.cargoHosted, null, null, http);
    var pub = new PubProtocolHandler(services.pubHosted, null, services.pubGroup, http);
    var composer = new ComposerProtocolHandler(services.composerHosted, null, null, http);
    var go = new GoProtocolHandler(services.goHosted, services.goProxy, services.goGroup, http);
    var terraform = new TerraformProtocolHandler(services.terraform, http);
    var swift = new SwiftProtocolHandler(services.swift, http);
    var conda = new CondaProtocolHandler(services.conda, http);
    var ansible = new AnsibleGalaxyProtocolHandler(services.ansible, services.ansibleMultipart, http);
    var apt = new AptProtocolHandler(services.apt, http);
    var alpine = new AlpineProtocolHandler(services.alpine, http);
    var r = new RProtocolHandler(services.r, http);
    var conan = new ConanProtocolHandler(services.conan, http);
    var maven = new MavenProtocolHandler(services.hosted, null, null, http);
    var docker = new DockerRepositoryProtocolHandler(http);
    return new RepositoryProtocolControllerTestSupport(
        new RepositoryProtocolDispatcher(runtimes,
            List.of(maven, docker, raw, helm, charts, pypi, yum, npm, cargo, pub, composer,
                go, terraform, swift, conda, ansible, apt, alpine, r, conan)), pub);
  }

  /** Only the services used by focused routing tests need to be provided. */
  public static final class Services {
    public MavenHostedService hosted;
    public GoHostedService goHosted;
    public GoProxyService goProxy;
    public GoGroupService goGroup;
    public HelmHostedService helmHosted;
    public NpmHostedService npmHosted;
    public NpmGroupService npmGroup;
    public NpmProxyService npmProxy;
    public NpmSearchService npmSearch;
    public NpmTokenOperations npmToken;
    public PypiHostedService pypiHosted;
    public PypiProxyService pypiProxy;
    public CargoHostedService cargoHosted;
    public PubHostedService pubHosted;
    public PubGroupService pubGroup;
    public ComposerHostedService composerHosted;
    public YumService yum;
    public RawHostedService rawHosted;
    public RawProxyService rawProxy;
    public RawGroupService rawGroup;
    public TerraformService terraform;
    public SwiftService swift;
    public CondaService conda;
    public AnsibleGalaxyService ansible;
    public AnsibleGalaxyMultipartReader ansibleMultipart;
    public AptService apt;
    public AlpineService alpine;
    public RService r;
    public ConanService conan;
  }

  void setStagingHttpSupport(
      com.github.klboke.kkrepo.server.staging.StagingHttpSupport support) {
    dispatcher.setInterceptors(List.of(
        new com.github.klboke.kkrepo.server.staging.StagingDispatchInterceptor(support)));
  }

  public void setPubStagingService(
      com.github.klboke.kkrepo.server.pub.PubStagingService service) {
    pub.setPubStagingService(service);
  }
}
