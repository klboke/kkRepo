package com.github.klboke.kkrepo.server.upload;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.protocol.ansible.AnsibleGalaxyPathParser;
import com.github.klboke.kkrepo.protocol.conan.ConanManifest;
import com.github.klboke.kkrepo.protocol.conan.ConanPathParser;
import com.github.klboke.kkrepo.protocol.conan.ConanReference;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPath;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPathParser;
import com.github.klboke.kkrepo.protocol.r.RPathParser;
import com.github.klboke.kkrepo.protocol.ohpm.OhpmException;
import com.github.klboke.kkrepo.server.apt.AptService;
import com.github.klboke.kkrepo.server.alpine.AlpineService;
import com.github.klboke.kkrepo.server.openvsx.OpenVsxHostedService;
import com.github.klboke.kkrepo.server.ansible.AnsibleGalaxyService;
import com.github.klboke.kkrepo.server.cargo.CargoHostedService;
import com.github.klboke.kkrepo.server.composer.ComposerHostedService;
import com.github.klboke.kkrepo.server.conda.CondaService;
import com.github.klboke.kkrepo.server.conan.ConanService;
import com.github.klboke.kkrepo.server.goartifact.GoHostedService;
import com.github.klboke.kkrepo.server.helm.HelmHostedService;
import com.github.klboke.kkrepo.server.maven.MavenExceptions;
import com.github.klboke.kkrepo.server.maven.MavenHostedService;
import com.github.klboke.kkrepo.server.maven.MavenResponse;
import com.github.klboke.kkrepo.server.maven.RepositoryRuntime;
import com.github.klboke.kkrepo.server.maven.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.npm.NpmHostedService;
import com.github.klboke.kkrepo.server.ohpm.OhpmAccess;
import com.github.klboke.kkrepo.server.ohpm.OhpmHostedService;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.ComponentUploadAccess;
import com.github.klboke.kkrepo.server.security.ManagementAuditFilter;
import com.github.klboke.kkrepo.server.pypi.PypiHostedService;
import com.github.klboke.kkrepo.server.pub.PubHostedService;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.r.RService;
import com.github.klboke.kkrepo.server.swift.SwiftService;
import com.github.klboke.kkrepo.server.swift.SwiftPublishLimits;
import com.github.klboke.kkrepo.server.terraform.TerraformService;
import com.github.klboke.kkrepo.protocol.terraform.TerraformPathParser;
import com.github.klboke.kkrepo.server.yum.YumService;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.http.MediaType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.MultiValueMap;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Service
public class ComponentUploadService {
  private static final List<UploadDefinition> DEFINITIONS = List.of(
      new UploadDefinition(
          "maven2",
          true,
          List.of(
              field("groupId", "STRING", "Group ID", false, "Component coordinates"),
              field("artifactId", "STRING", "Artifact ID", false, "Component coordinates"),
              field("version", "STRING", "Version", false, "Component coordinates"),
              field("generate-pom", "BOOLEAN", "Generate a POM file with these coordinates", true,
                  "Component coordinates"),
              field("packaging", "STRING", "Packaging", true, "Component coordinates")),
          List.of(
              field("classifier", "STRING", "Classifier", true, null),
              field("extension", "STRING", "Extension", false, null),
              field("asset", "FILE", "Asset", false, null))),
      singleAsset("npm"),
      new UploadDefinition("ohpm", false,
          List.of(field("tag", "STRING", "Distribution tag (defaults to latest)", true, "Publication metadata")),
          List.of(
              field("asset", "FILE", "HAR archive or HSP tgz bundle", false, null),
              field("hsp", "FILE", "HSP file paired with the interface HAR", true, null))),
      singleAsset("pypi"),
      singleAsset("helm"),
      singleAsset("go"),
      singleAsset("cargo"),
      singleAsset("pub"),
      new UploadDefinition(
          "composer",
          false,
          List.of(
              field("name", "STRING", "Package name override (vendor/package)", true,
                  "Component coordinates"),
              field("version", "STRING", "Package version override", true,
                  "Component coordinates")),
          List.of(field("asset", "FILE", "Composer archive", false, null))),
      new UploadDefinition(
          "terraform",
          false,
          List.of(
              field("kind", "STRING", "module or provider", false, "Component coordinates"),
              field("namespace", "STRING", "Namespace", false, "Component coordinates"),
              field("name", "STRING", "Module name or provider type", false, "Component coordinates"),
              field("version", "STRING", "Semantic version", false, "Component coordinates"),
              field("system", "STRING", "Module target system", true, "Component coordinates"),
              field("os", "STRING", "Provider operating system", true, "Component coordinates"),
              field("arch", "STRING", "Provider architecture", true, "Component coordinates")),
          List.of(field("asset", "FILE", "Terraform module/provider archive", false, null))),
      new UploadDefinition(
          "swift",
          false,
          List.of(
              field("scope", "STRING", "Package scope", false, "Component coordinates"),
              field("name", "STRING", "Package name", false, "Component coordinates"),
              field("version", "STRING", "Semantic version", false, "Component coordinates"),
              field("metadata", "STRING", "Registry metadata JSON", true, "Publication metadata"),
              field("signature-format", "STRING", "Source signature format (cms-1.0.0)", true,
                  "Publication metadata")),
          List.of(
              field("source-archive", "FILE", "Swift source archive", false, null),
              field("source-archive-signature", "FILE", "Optional source archive CMS signature", true, null),
              field("metadata-signature", "FILE", "Optional metadata signature", true, null))),
      singleAsset("ansiblegalaxy"),
      new UploadDefinition(
          "conda",
          false,
          List.of(
              field("channel", "STRING", "Nested channel path", true, "Component coordinates"),
              field("subdir", "STRING", "Conda subdir, for example linux-64 or noarch", false,
                  "Component coordinates")),
          List.of(field("asset", "FILE", "Conda .conda or .tar.bz2 package", false, null))),
      new UploadDefinition(
          "conan",
          true,
          List.of(
              field("name", "STRING", "Recipe name", false, "Component coordinates"),
              field("version", "STRING", "Recipe version", false, "Component coordinates"),
              field("user", "STRING", "Recipe user", true, "Component coordinates"),
              field("channel", "STRING", "Recipe channel", true, "Component coordinates"),
              field("rrev", "STRING", "Recipe revision", false, "Revision coordinates"),
              field("package-id", "STRING", "Binary package ID", true, "Revision coordinates"),
              field("prev", "STRING", "Binary package revision", true, "Revision coordinates")),
          List.of(
              field("filename", "STRING", "Revision-relative file path", true, null),
              field("asset", "FILE", "Revision file", false, null))),
      singleAsset("apt"),
      new UploadDefinition(
          "alpine",
          false,
          List.of(
              field("distribution", "STRING", "Distribution, for example v3.23 or edge", false,
                  "Repository namespace"),
              field("channel", "STRING", "Channel, for example main or community", false,
                  "Repository namespace"),
              field("repositoryArchitecture", "STRING", "Repository architecture", false,
                  "Repository namespace")),
          List.of(field("asset", "FILE", "Alpine .apk package", false, null))),
      new UploadDefinition("r", false, List.of(), List.of(
          field("asset", "FILE", "R source or binary package", false, null),
          field("pathId", "STRING", "Package Path (defaults to src/contrib)", true, null))),
      singleAsset("openvsx"),
      singleAsset("nuget"),
      singleAsset("rubygems"),
      yumUpload(),
      rawUpload());

  private final ComponentUploadAccess uploadAccess;
  private final RepositoryRuntimeRegistry registry;
  private final AssetDao assetDao;
  private final MavenHostedService mavenHosted;
  private final NpmHostedService npmHosted;
  private final PypiHostedService pypiHosted;
  private final HelmHostedService helmHosted;
  private GoHostedService goHosted;
  private final CargoHostedService cargoHosted;
  private final PubHostedService pubHosted;
  private final ComposerHostedService composerHosted;
  private final RawHostedService rawHosted;
  private final YumService yumService;
  private final TerraformService terraformService;
  private final SwiftService swiftService;
  private AnsibleGalaxyService ansibleGalaxyService;
  private CondaService condaService;
  private ConanService conanService;
  private AptService aptService;
  private AlpineService alpineService;
  private RService rService;
  private OpenVsxHostedService openVsxHosted;
  private com.github.klboke.kkrepo.server.repositories.GroupWriteTargetService groupWriteTarget;
  private OhpmHostedService ohpmHosted;
  private OhpmAccess ohpmAccess;
  private final MavenPathParser mavenPathParser = new MavenPathParser();
  private final TerraformPathParser terraformPathParser = new TerraformPathParser();

  @Autowired
  public ComponentUploadService(
      ComponentUploadAccess uploadAccess,
      RepositoryRuntimeRegistry registry,
      AssetDao assetDao,
      MavenHostedService mavenHosted,
      NpmHostedService npmHosted,
      PypiHostedService pypiHosted,
      HelmHostedService helmHosted,
      CargoHostedService cargoHosted,
      PubHostedService pubHosted,
      ComposerHostedService composerHosted,
      RawHostedService rawHosted,
      YumService yumService,
      TerraformService terraformService,
      SwiftService swiftService) {
    this.uploadAccess = uploadAccess;
    this.registry = registry;
    this.assetDao = assetDao;
    this.mavenHosted = mavenHosted;
    this.npmHosted = npmHosted;
    this.pypiHosted = pypiHosted;
    this.helmHosted = helmHosted;
    this.cargoHosted = cargoHosted;
    this.pubHosted = pubHosted;
    this.composerHosted = composerHosted;
    this.rawHosted = rawHosted;
    this.yumService = yumService;
    this.terraformService = terraformService;
    this.swiftService = swiftService;
  }

  public ComponentUploadService(
      ComponentUploadAccess uploadAccess,
      RepositoryRuntimeRegistry registry,
      AssetDao assetDao,
      MavenHostedService mavenHosted,
      NpmHostedService npmHosted,
      PypiHostedService pypiHosted,
      HelmHostedService helmHosted,
      CargoHostedService cargoHosted,
      PubHostedService pubHosted,
      ComposerHostedService composerHosted,
      RawHostedService rawHosted,
      YumService yumService,
      TerraformService terraformService) {
    this(uploadAccess, registry, assetDao, mavenHosted, npmHosted, pypiHosted, helmHosted, cargoHosted,
        pubHosted, composerHosted, rawHosted, yumService, terraformService, null);
  }

  public ComponentUploadService(
      ComponentUploadAccess uploadAccess,
      RepositoryRuntimeRegistry registry, AssetDao assetDao, MavenHostedService mavenHosted,
      NpmHostedService npmHosted, PypiHostedService pypiHosted, HelmHostedService helmHosted,
      CargoHostedService cargoHosted, PubHostedService pubHosted, ComposerHostedService composerHosted,
      RawHostedService rawHosted, YumService yumService) {
    this(uploadAccess, registry, assetDao, mavenHosted, npmHosted, pypiHosted, helmHosted, cargoHosted,
        pubHosted, composerHosted, rawHosted, yumService, null, null);
  }

  /** Backward-compatible constructor used by existing focused upload tests. */
  public ComponentUploadService(
      ComponentUploadAccess uploadAccess,
      RepositoryRuntimeRegistry registry,
      AssetDao assetDao,
      MavenHostedService mavenHosted,
      NpmHostedService npmHosted,
      PypiHostedService pypiHosted,
      HelmHostedService helmHosted,
      CargoHostedService cargoHosted,
      PubHostedService pubHosted,
      RawHostedService rawHosted,
      YumService yumService) {
    this(uploadAccess, registry, assetDao, mavenHosted, npmHosted, pypiHosted, helmHosted, cargoHosted,
        pubHosted, null, rawHosted, yumService, null, null);
  }

  public List<UploadDefinition> definitions() {
    return DEFINITIONS;
  }

  @Autowired(required = false)
  void setAnsibleGalaxyService(AnsibleGalaxyService ansibleGalaxyService) {
    this.ansibleGalaxyService = ansibleGalaxyService;
  }

  @Autowired(required = false)
  void setGoHostedService(GoHostedService goHosted) {
    this.goHosted = goHosted;
  }

  @Autowired(required = false)
  void setCondaService(CondaService condaService) {
    this.condaService = condaService;
  }

  @Autowired(required = false)
  void setConanService(ConanService conanService) {
    this.conanService = conanService;
  }

  @Autowired(required = false)
  void setAptService(AptService aptService) {
    this.aptService = aptService;
  }

  @Autowired(required = false)
  void setAlpineService(AlpineService alpineService) {
    this.alpineService = alpineService;
  }

  @Autowired(required = false)
  void setRService(RService rService) {
    this.rService = rService;
  }

  @Autowired(required = false)
  void setOpenVsxHostedService(OpenVsxHostedService openVsxHosted) {
    this.openVsxHosted = openVsxHosted;
  }

  @Autowired(required = false)
  void setGroupWriteTargetService(
      com.github.klboke.kkrepo.server.repositories.GroupWriteTargetService groupWriteTarget) {
    this.groupWriteTarget = groupWriteTarget;
  }

  @Autowired
  void setOhpmSupport(OhpmHostedService ohpmHosted, OhpmAccess ohpmAccess) {
    this.ohpmHosted = ohpmHosted;
    this.ohpmAccess = ohpmAccess;
  }

  public UploadDefinition definition(String format) {
    String normalized = normalizeFormat(format);
    return DEFINITIONS.stream()
        .filter(def -> def.format().equals(normalized))
        .findFirst()
        .orElseThrow(() -> new UploadValidationException("Unsupported upload format: " + format));
  }

  public UploadResult upload(
      String repository,
      Map<String, String[]> rawFields,
      MultiValueMap<String, MultipartFile> rawFiles,
      AuthenticatedSubject subject,
      String createdByIp) throws IOException {
    RepositoryRuntime runtime = registry.resolve(repository)
        .orElseThrow(() -> new MavenExceptions.MavenNotFoundException("Repository not found: " + repository));
    if (runtime.isGroup() && groupWriteTarget != null) {
      runtime = groupWriteTarget.requireWriteTarget(runtime);
    }
    uploadAccess.require(subject, runtime);
    String createdBy = subject.userId();
    if (!runtime.online()) {
      throw new UploadValidationException("Repository is offline: " + repository);
    }
    if (!runtime.isHosted()) {
      throw new MavenExceptions.MethodNotAllowed("Upload is only valid on hosted repositories");
    }
    if (runtime.format() == RepositoryFormat.TERRAFORM
        && rawFiles.values().stream()
            .flatMap(List::stream)
            .filter(file -> file != null && !file.isEmpty())
            .count() != 1) {
      throw new UploadValidationException("Terraform upload requires exactly one archive");
    }
    String format = formatLabel(runtime.format());
    if (runtime.format() == RepositoryFormat.OHPM) {
      Set<String> names = new LinkedHashSet<>();
      for (var entry : rawFiles.entrySet()) {
        String name = stripFormatPrefix(format, entry.getKey());
        if (!List.of("asset", "hsp").contains(name) || entry.getValue().size() != 1 || !names.add(name)) {
          throw new UploadValidationException("OHPM upload requires one HAR and an optional HSP file");
        }
      }
      boolean hasTag = false;
      for (var entry : rawFields.entrySet()) {
        if ("tag".equals(stripFormatPrefix(format, entry.getKey()))) {
          if (hasTag || entry.getValue().length != 1) {
            throw new UploadValidationException("OHPM upload requires a single distribution tag");
          }
          hasTag = true;
        }
      }
    }
    NormalizedUpload upload = normalize(format, rawFields, rawFiles);
    List<String> paths = switch (runtime.format()) {
      case MAVEN2 -> uploadMaven(runtime, upload, subject, createdBy, createdByIp);
      case NPM -> uploadNpm(runtime, upload, createdBy, createdByIp);
      case PYPI -> uploadPypi(runtime, upload, createdBy, createdByIp);
      case HELM -> uploadHelm(runtime, upload, createdBy, createdByIp);
      case GO -> uploadGo(runtime, upload, createdBy, createdByIp);
      case CARGO -> uploadCargo(runtime, upload, createdBy, createdByIp);
      case PUB -> uploadPub(runtime, upload, createdBy, createdByIp);
      case COMPOSER -> uploadComposer(runtime, upload, createdBy, createdByIp);
      case TERRAFORM -> uploadTerraform(runtime, upload, createdBy, createdByIp);
      case SWIFT -> uploadSwift(runtime, upload, createdBy, createdByIp);
      case ANSIBLEGALAXY -> uploadAnsible(runtime, upload, createdBy, createdByIp);
      case CONDA -> uploadConda(runtime, upload, createdBy, createdByIp);
      case CONAN -> uploadConan(runtime, upload, createdBy, createdByIp);
      case APT -> uploadApt(runtime, upload, createdBy, createdByIp);
      case ALPINE -> uploadAlpine(runtime, upload, createdBy, createdByIp);
      case R -> uploadR(runtime, upload, createdBy, createdByIp);
      case OPENVSX -> uploadOpenVsx(runtime, upload, createdBy, createdByIp);
      case GITLFS -> throw new UploadValidationException("Git LFS uploads must use the Git LFS Batch/basic API");
      case OHPM -> uploadOhpm(runtime, upload, createdBy, createdByIp);
      case HUGGINGFACE -> throw new UploadValidationException(
          "Hugging Face Models repositories are proxy-only");
      case DOCKER -> throw new UploadValidationException("Docker hosted upload must use the Docker Registry V2 API");
      case NUGET -> uploadSingleRaw(runtime, upload, "NuGet", createdBy, createdByIp);
      case RUBYGEMS -> uploadSingleRaw(runtime, upload, "RubyGems", createdBy, createdByIp);
      case YUM -> uploadYum(runtime, upload, createdBy, createdByIp);
      case RAW -> uploadRaw(runtime, upload, subject, createdBy, createdByIp);
    };
    return new UploadResult(paths);
  }

  private List<String> uploadGo(
      RepositoryRuntime runtime,
      NormalizedUpload upload,
      String createdBy,
      String createdByIp) throws IOException {
    if (goHosted == null) {
      throw new UploadValidationException("Go upload service is unavailable");
    }
    if (upload.assets().size() != 1) {
      throw new UploadValidationException("Go upload requires exactly one module zip");
    }
    AssetUpload asset = upload.assets().getFirst();
    if (asset.file().getOriginalFilename() == null
        || asset.file().getOriginalFilename().isBlank()) {
      throw new UploadValidationException("Go module zip filename is required");
    }
    String filename = originalFilename(asset.file());
    try (InputStream body = asset.file().getInputStream()) {
      return List.of(goHosted.publish(
          runtime, filename, body, createdBy, createdByIp).archivePath());
    }
  }

  private List<String> uploadOhpm(RepositoryRuntime runtime, NormalizedUpload upload,
      String actor, String remoteAddress) throws IOException {
    if (ohpmHosted == null || ohpmAccess == null) throw new UploadValidationException("OHPM upload is unavailable");
    if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes context)) {
      throw new OhpmException(401, "Authentication required");
    }
    context.getRequest().setAttribute(ManagementAuditFilter.OPERATION_DETAILS_ATTRIBUTE,
        Map.of("format", "ohpm", "operation", "management_publish", "repository", runtime.name()));
    AssetUpload har = asset(upload, "asset", false);
    AssetUpload hsp = asset(upload, "hsp", true);
    String filename = originalFilename(har.file());
    boolean bundle = filename.endsWith(".tgz") || filename.endsWith(".tar.gz");
    if (bundle && hsp != null || !bundle && !filename.endsWith(".har")
        || hsp != null && !originalFilename(hsp.file()).endsWith(".hsp")) {
      throw new UploadValidationException("Upload a HAR and optional HSP, or one HSP tgz bundle");
    }
    java.util.function.BiConsumer<com.github.klboke.kkrepo.protocol.ohpm.OhpmPackageId, Boolean> authorize =
        (packageId, existing) -> {
          context.getRequest().setAttribute(ManagementAuditFilter.OPERATION_DETAILS_ATTRIBUTE,
              Map.of("format", "ohpm", "operation", "management_publish", "repository", runtime.name(),
                  "package", packageId.id()));
          ohpmAccess.requireManagementPublish(context.getRequest(), runtime.name(), packageId.id(), existing);
        };
    try (InputStream harInput = har.file().getInputStream();
         InputStream hspInput = hsp == null ? null : hsp.file().getInputStream()) {
      return bundle ? ohpmHosted.publishArchiveBundle(runtime, harInput, upload.fields().get("tag"),
          actor, remoteAddress, authorize) : ohpmHosted.publishArchives(runtime, harInput, hspInput,
          upload.fields().get("tag"), actor, remoteAddress, authorize);
    }
  }

  private List<String> uploadConda(
      RepositoryRuntime runtime,
      NormalizedUpload upload,
      String createdBy,
      String createdByIp) throws IOException {
    if (condaService == null) {
      throw new UploadValidationException("Conda upload service is unavailable");
    }
    if (upload.assets().size() != 1) {
      throw new UploadValidationException("Conda upload requires exactly one package");
    }
    String channel = upload.fields().getOrDefault("channel", "").trim();
    String subdir = requireField(upload.fields(), "subdir").trim();
    AssetUpload asset = upload.assets().getFirst();
    String filename = asset.file().getOriginalFilename();
    if (filename == null || filename.isBlank()) {
      throw new UploadValidationException("Conda package filename is required");
    }
    String path = (channel.isBlank() ? "" : channel + "/") + subdir + "/" + filename;
    try (InputStream body = asset.file().getInputStream()) {
      condaService.put(
          runtime, path, body, asset.file().getContentType(), createdBy, createdByIp);
    }
    return List.of(path);
  }

  private List<String> uploadConan(
      RepositoryRuntime runtime,
      NormalizedUpload upload,
      String createdBy,
      String createdByIp) throws IOException {
    if (conanService == null) {
      throw new UploadValidationException("Conan upload service is unavailable");
    }
    String packageId = blankToNull(upload.fields().get("package-id"));
    String packageRevision = blankToNull(upload.fields().get("prev"));
    if ((packageId == null) != (packageRevision == null)) {
      throw new UploadValidationException(
          "Conan package-id and prev must either both be provided or both be omitted");
    }
    ConanReference reference;
    try {
      reference = new ConanReference(
          requireField(upload.fields(), "name"),
          requireField(upload.fields(), "version"),
          blankToNull(upload.fields().get("user")),
          blankToNull(upload.fields().get("channel")),
          requireField(upload.fields(), "rrev"),
          packageId,
          packageRevision);
    } catch (IllegalArgumentException invalid) {
      throw new UploadValidationException(invalid.getMessage());
    }
    List<ConanUploadAsset> files = new ArrayList<>();
    for (AssetUpload asset : upload.assets()) {
      String filename = blankToNull(asset.fields().get("filename"));
      if (filename == null) filename = originalFilename(asset.file());
      if (!ConanPathParser.validFilePath(filename)) {
        throw new UploadValidationException("Invalid Conan revision file path: " + filename);
      }
      files.add(new ConanUploadAsset(filename, asset));
    }
    long manifests = files.stream()
        .filter(file -> ConanManifest.FILE_NAME.equals(file.path()))
        .count();
    if (manifests != 1) {
      throw new UploadValidationException(
          "Conan upload requires exactly one conanmanifest.txt commit file");
    }
    files.sort(Comparator.comparing(file -> ConanManifest.FILE_NAME.equals(file.path())));
    List<String> published = new ArrayList<>(files.size());
    for (ConanUploadAsset file : files) {
      String route = conanFileRoute(reference, file.path());
      String sha1;
      try (InputStream digestInput = file.asset().file().getInputStream()) {
        sha1 = sha1(digestInput);
      }
      try (InputStream input = file.asset().file().getInputStream()) {
        conanService.putInternal(
            runtime,
            route,
            input,
            file.asset().file().getSize(),
            file.asset().file().getContentType(),
            sha1,
            createdBy,
            createdByIp);
      }
      published.add(file.path());
    }
    return List.copyOf(published);
  }

  private static String conanFileRoute(ConanReference reference, String path) {
    String route = "v2/conans/" + reference.name() + "/" + reference.version() + "/"
        + reference.routeUser() + "/" + reference.routeChannel() + "/revisions/"
        + reference.recipeRevision();
    if (reference.packageId() != null) {
      route += "/packages/" + reference.packageId() + "/revisions/"
          + reference.packageRevision();
    }
    return route + "/files/" + path;
  }

  private static String sha1(InputStream input) throws IOException {
    MessageDigest digest;
    try {
      digest = MessageDigest.getInstance("SHA-1");
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-1 is unavailable", impossible);
    }
    byte[] buffer = new byte[64 * 1024];
    for (int read; (read = input.read(buffer)) >= 0;) {
      if (read > 0) digest.update(buffer, 0, read);
    }
    return java.util.HexFormat.of().formatHex(digest.digest());
  }

  private List<String> uploadApt(
      RepositoryRuntime runtime,
      NormalizedUpload upload,
      String createdBy,
      String createdByIp) throws IOException {
    if (aptService == null) {
      throw new UploadValidationException("APT upload service is unavailable");
    }
    AssetUpload asset = singleAsset(upload, "APT");
    String filename = originalFilename(asset.file());
    if (!filename.toLowerCase(Locale.ROOT).endsWith(".deb")) {
      throw new UploadValidationException("APT upload requires a .deb package");
    }
    try (InputStream body = asset.file().getInputStream()) {
      return List.of(aptService.publish(
          runtime, filename, body, null, null, createdBy, createdByIp).path());
    }
  }

  private List<String> uploadAlpine(
      RepositoryRuntime runtime,
      NormalizedUpload upload,
      String createdBy,
      String createdByIp) throws IOException {
    if (alpineService == null) {
      throw new UploadValidationException("Alpine upload service is unavailable");
    }
    AssetUpload asset = singleAsset(upload, "Alpine");
    String filename = originalFilename(asset.file());
    if (!filename.toLowerCase(Locale.ROOT).endsWith(".apk")) {
      throw new UploadValidationException("Alpine upload requires an .apk package");
    }
    String distribution = requireField(upload.fields(), "distribution");
    String channel = requireField(upload.fields(), "channel");
    String architecture = requireField(upload.fields(), "repositoryArchitecture");
    try (InputStream body = asset.file().getInputStream()) {
      return List.of(alpineService.publish(
          runtime,
          distribution,
          channel,
          architecture,
          filename,
          body,
          createdBy,
          createdByIp).path());
    }
  }

  private List<String> uploadR(
      RepositoryRuntime runtime,
      NormalizedUpload upload,
      String createdBy,
      String createdByIp) throws IOException {
    if (rService == null) {
      throw new UploadValidationException("R upload service is unavailable");
    }
    AssetUpload asset = singleAsset(upload, "R");
    String filename = originalFilename(asset.file());
    String namespace = blankToNull(asset.fields().get("pathId"));
    String target = namespace == null ? RService.SOURCE_NAMESPACE : namespace;
    var path = new RPathParser().parse(target + "/" + filename);
    if (!path.hostedPackage() || !target.equals(path.namespace())) {
      throw new UploadValidationException("R upload requires a canonical package filename and Package Path");
    }
    try (InputStream body = asset.file().getInputStream()) {
      if (namespace != null) {
        return List.of(rService.publish(runtime, namespace, filename, body, createdBy, createdByIp).path());
      }
      return List.of(rService.publish(
          runtime, filename, body, createdBy, createdByIp).path());
    }
  }

  private List<String> uploadOpenVsx(
      RepositoryRuntime runtime,
      NormalizedUpload upload,
      String createdBy,
      String createdByIp) throws IOException {
    if (openVsxHosted == null) {
      throw new UploadValidationException("Open VSX upload service is unavailable");
    }
    AssetUpload asset = singleAsset(upload, "Open VSX");
    String filename = originalFilename(asset.file());
    if (!filename.toLowerCase(Locale.ROOT).endsWith(".vsix")) {
      throw new UploadValidationException("Open VSX upload requires a .vsix extension package");
    }
    try (InputStream body = asset.file().getInputStream()) {
      return List.of(openVsxHosted.publish(
          runtime, body, createdBy, createdByIp, "", runtime.name()).path());
    }
  }

  private List<String> uploadTerraform(
      RepositoryRuntime runtime, NormalizedUpload upload, String createdBy, String createdByIp) throws IOException {
    if (terraformService == null) throw new UploadValidationException("Terraform upload service is unavailable");
    if (upload.assets().size() != 1) {
      throw new UploadValidationException("Terraform upload requires exactly one archive");
    }
    String kind = requireField(upload.fields(), "kind").trim().toLowerCase(Locale.ROOT);
    String namespace = requireField(upload.fields(), "namespace");
    String name = requireField(upload.fields(), "name");
    String version = requireField(upload.fields(), "version");
    AssetUpload asset = upload.assets().getFirst();
    String filename = asset.file().getOriginalFilename();
    if (filename == null || filename.isBlank()) filename = "terraform.zip";
    String path;
    String disposition = null;
    String protocols = null;
    if ("module".equals(kind)) {
      String system = requireField(upload.fields(), "system");
      path = "v1/modules/" + namespace + "/" + name + "/" + system + "/" + version + "/" + filename;
    } else if ("provider".equals(kind)) {
      String os = requireField(upload.fields(), "os");
      String arch = requireField(upload.fields(), "arch");
      protocols = upload.fields().get("protocols");
      path = "v1/providers/" + namespace + "/" + name + "/" + version + "/download/" + os + "/" + arch;
      disposition = "attachment; filename=\"" + filename.replace("\"", "") + "\"";
    } else {
      throw new UploadValidationException("terraform.kind must be module or provider");
    }
    try (var body = asset.file().getInputStream()) {
      terraformService.put(runtime, terraformPathParser.parse(path), body, asset.file().getContentType(),
          disposition, protocols, createdBy, createdByIp);
    }
    return List.of(path);
  }

  private List<String> uploadSwift(
      RepositoryRuntime runtime, NormalizedUpload upload, String createdBy, String createdByIp) throws IOException {
    if (swiftService == null) {
      throw new UploadValidationException("Swift upload service is unavailable");
    }
    String scope = requireField(upload.fields(), "scope");
    String name = requireField(upload.fields(), "name");
    String version = requireField(upload.fields(), "version");
    AssetUpload archive = asset(upload, "source-archive", false);
    AssetUpload sourceSignature = asset(upload, "source-archive-signature", true);
    AssetUpload metadataSignature = asset(upload, "metadata-signature", true);
    String metadata = blankToNull(upload.fields().get("metadata"));
    if (metadata != null
        && utf8LengthExceeds(metadata, SwiftPublishLimits.MAX_METADATA_BYTES)) {
      throw new UploadValidationException("swift.metadata exceeds the 1 MiB size limit");
    }
    try (InputStream body = archive.file().getInputStream()) {
      swiftService.publishUpload(
          runtime,
          scope,
          name,
          version,
          body,
          metadata,
          bytes(sourceSignature, SwiftPublishLimits.MAX_SOURCE_ARCHIVE_SIGNATURE_BYTES),
          bytes(metadataSignature, SwiftPublishLimits.MAX_METADATA_SIGNATURE_BYTES),
          blankToNull(upload.fields().get("signature-format")),
          null,
          createdBy,
          createdByIp);
    }
    return List.of(scope + "/" + name + "/" + version);
  }

  private List<String> uploadAnsible(
      RepositoryRuntime runtime, NormalizedUpload upload, String createdBy, String createdByIp)
      throws IOException {
    if (ansibleGalaxyService == null) {
      throw new UploadValidationException("Ansible upload service is unavailable");
    }
    AssetUpload asset = singleAsset(upload, "Ansible Galaxy");
    String filename = originalFilename(asset.file());
    if (!AnsibleGalaxyPathParser.isArtifactFilename(filename)) {
      throw new UploadValidationException(
          "Ansible Galaxy upload requires a canonical namespace-name-version.tar.gz archive");
    }
    String path = AnsibleGalaxyPathParser.ARTIFACT_BASE + filename;
    try (InputStream body = asset.file().getInputStream()) {
      ansibleGalaxyService.putArtifact(runtime, path, body, createdBy, createdByIp);
    }
    return List.of(path);
  }

  private List<String> uploadMaven(
      RepositoryRuntime runtime,
      NormalizedUpload upload,
      AuthenticatedSubject subject,
      String createdBy,
      String createdByIp) throws IOException {
    String groupId = requireField(upload.fields(), "groupId");
    String artifactId = requireField(upload.fields(), "artifactId");
    String version = requireField(upload.fields(), "version");
    validateMavenSegment("groupId", groupId);
    validateMavenSegment("artifactId", artifactId);
    validateMavenSegment("version", version);
    List<AssetUpload> assets = upload.assets();
    if (assets.isEmpty()) {
      throw new UploadValidationException("Maven upload requires at least one asset");
    }
    List<MavenUploadItem> items = new ArrayList<>();
    boolean hasPom = false;
    for (AssetUpload asset : assets) {
      String extension = normalizeExtension(requireAssetField(asset, "extension"));
      String classifier = blankToNull(asset.fields().get("classifier"));
      validateMavenSegment(asset.key() + ".extension", extension);
      if (classifier != null) {
        validateMavenSegment(asset.key() + ".classifier", classifier);
      }
      if ("pom".equals(extension) && classifier == null) {
        hasPom = true;
      }
      String path = mavenPath(groupId, artifactId, version, classifier, extension);
      items.add(new MavenUploadItem(path, contentType(extension), asset.file(), null));
    }
    if (truthy(upload.fields().get("generate-pom")) && !hasPom) {
      String packaging = blankToNull(upload.fields().get("packaging"));
      String pom = generatedPom(groupId, artifactId, version, packaging);
      String path = mavenPath(groupId, artifactId, version, null, "pom");
      items.add(new MavenUploadItem(
          path, MediaType.APPLICATION_XML_VALUE, null, pom.getBytes(StandardCharsets.UTF_8)));
    }
    // Like Nexus MavenUploadHandlerSupport.doValidation: the uploaded assets are authorized; the
    // generated POM shares their coordinates and is not checked separately.
    requireEachDestination(runtime, subject,
        items.stream().filter(item -> item.file() != null).map(MavenUploadItem::path).toList());
    ensureNoExistingAssets(runtime, items.stream().map(MavenUploadItem::path).toList());
    for (MavenUploadItem item : items) {
      MavenPath mavenPath = mavenPathParser.parsePath(item.path());
      if (item.file() != null) {
        try (var input = item.file().getInputStream()) {
          mavenHosted.put(runtime, mavenPath, input, item.contentType(), createdBy, createdByIp, true);
        }
      } else {
        mavenHosted.put(runtime, mavenPath,
            new ByteArrayInputStream(item.body()), item.contentType(), createdBy, createdByIp, true);
      }
    }
    return items.stream().map(MavenUploadItem::path).toList();
  }

  private List<String> uploadNpm(
      RepositoryRuntime runtime,
      NormalizedUpload upload,
      String createdBy,
      String createdByIp) throws IOException {
    AssetUpload asset = singleAsset(upload, "npm");
    npmHosted.uploadTarball(runtime, asset.file(), createdBy, createdByIp);
    return List.of(originalFilename(asset.file()));
  }

  private List<String> uploadPypi(
      RepositoryRuntime runtime,
      NormalizedUpload upload,
      String createdBy,
      String createdByIp) throws IOException {
    AssetUpload asset = singleAsset(upload, "PyPI");
    pypiHosted.uploadAsset(runtime, asset.file(), createdBy, createdByIp);
    return List.of(originalFilename(asset.file()));
  }

  private List<String> uploadHelm(
      RepositoryRuntime runtime,
      NormalizedUpload upload,
      String createdBy,
      String createdByIp) throws IOException {
    AssetUpload asset = singleAsset(upload, "Helm");
    helmHosted.push(runtime, asset.file(), createdBy, createdByIp);
    return List.of(originalFilename(asset.file()));
  }

  private List<String> uploadCargo(
      RepositoryRuntime runtime,
      NormalizedUpload upload,
      String createdBy,
      String createdByIp) throws IOException {
    AssetUpload asset = singleAsset(upload, "Cargo");
    String filename = originalFilename(asset.file());
    if (!filename.endsWith(".crate")) {
      throw new UploadValidationException("Cargo upload requires a .crate asset");
    }
    try (var input = asset.file().getInputStream()) {
      return List.of(cargoHosted.uploadCrate(runtime, input, createdBy, createdByIp));
    }
  }

  private List<String> uploadPub(
      RepositoryRuntime runtime,
      NormalizedUpload upload,
      String createdBy,
      String createdByIp) throws IOException {
    AssetUpload asset = singleAsset(upload, "Pub");
    String filename = originalFilename(asset.file());
    if (!filename.endsWith(".tar.gz")) {
      throw new UploadValidationException("Pub upload requires a .tar.gz archive");
    }
    try (var input = asset.file().getInputStream()) {
      return List.of(pubHosted.uploadArchive(runtime, input, createdBy, createdByIp, "component-upload"));
    }
  }

  private List<String> uploadComposer(
      RepositoryRuntime runtime,
      NormalizedUpload upload,
      String createdBy,
      String createdByIp) throws IOException {
    AssetUpload asset = singleAsset(upload, "Composer");
    String filename = originalFilename(asset.file());
    String lower = filename.toLowerCase(Locale.ROOT);
    if (!(lower.endsWith(".zip") || lower.endsWith(".tar") || lower.endsWith(".tar.gz")
        || lower.endsWith(".tgz") || lower.endsWith(".tar.bz2") || lower.endsWith(".tbz2"))) {
      throw new UploadValidationException("Composer upload requires a ZIP or TAR archive");
    }
    try (var input = asset.file().getInputStream()) {
      return List.of(composerHosted.uploadArchive(
          runtime,
          input,
          filename,
          asset.file().getContentType(),
          blankToNull(upload.fields().get("name")),
          blankToNull(upload.fields().get("version")),
          createdBy,
          createdByIp));
    }
  }

  private List<String> uploadRaw(
      RepositoryRuntime runtime,
      NormalizedUpload upload,
      AuthenticatedSubject subject,
      String createdBy,
      String createdByIp) throws IOException {
    List<RawUploadItem> items = new ArrayList<>(upload.assets().size());
    for (AssetUpload asset : upload.assets()) {
      String filename = blankToNull(asset.fields().get("filename"));
      if (filename == null) {
        filename = originalFilename(asset.file());
      }
      items.add(new RawUploadItem(
          rawPath(upload.fields().get("directory"), filename), asset.file()));
    }
    // NuGet/RubyGems reuse this writer but keep the repository-level check.
    if (runtime.format() == RepositoryFormat.RAW) {
      requireEachDestination(runtime, subject, items.stream().map(RawUploadItem::path).toList());
    }
    ensureNoExistingAssets(runtime, items.stream().map(RawUploadItem::path).toList());
    for (RawUploadItem item : items) {
      try (var input = item.file().getInputStream()) {
        rawHosted.put(
            runtime, item.path(), input, item.file().getContentType(), createdBy, createdByIp);
      }
    }
    return items.stream().map(RawUploadItem::path).toList();
  }

  /**
   * Checks EDIT on every destination before touching storage, so a partially denied batch writes
   * nothing. Matches Nexus UploadHandlerSupport.ensurePermitted (400 with the denied path).
   */
  private void requireEachDestination(RepositoryRuntime runtime, AuthenticatedSubject subject, List<String> paths) {
    uploadAccess.firstDeniedPath(subject, runtime, paths).ifPresent(denied -> {
      throw new UploadValidationException("Not authorized for requested path '/" + denied + "'");
    });
  }

  private List<String> uploadSingleRaw(
      RepositoryRuntime runtime,
      NormalizedUpload upload,
      String label,
      String createdBy,
      String createdByIp) throws IOException {
    singleAsset(upload, label);
    return uploadRaw(runtime, upload, null, createdBy, createdByIp);
  }

  private List<String> uploadYum(
      RepositoryRuntime runtime,
      NormalizedUpload upload,
      String createdBy,
      String createdByIp) throws IOException {
    AssetUpload asset = singleAsset(upload, "Yum");
    String filename = blankToNull(asset.fields().get("filename"));
    if (filename == null) {
      filename = originalFilename(asset.file());
    }
    String path = rawPath(upload.fields().get("directory"), filename);
    ensureNoExistingAssets(runtime, List.of(path));
    try (var input = asset.file().getInputStream()) {
      yumService.put(runtime, path, input, asset.file().getContentType(), createdBy, createdByIp);
    }
    return List.of(path);
  }

  private NormalizedUpload normalize(
      String format,
      Map<String, String[]> rawFields,
      MultiValueMap<String, MultipartFile> rawFiles) {
    Map<String, String> fields = new LinkedHashMap<>();
    rawFields.forEach((key, values) -> {
      String normalized = stripFormatPrefix(format, key);
      if (normalized == null || normalized.isBlank() || "repository".equals(normalized)
          || "NX-ANTI-CSRF-TOKEN".equals(normalized)) {
        return;
      }
      String value = firstValue(values);
      if (value != null) fields.put(normalized, value);
    });

    Map<String, MultipartFile> files = new LinkedHashMap<>();
    rawFiles.forEach((key, values) -> {
      String normalized = stripFormatPrefix(format, key);
      MultipartFile file = firstFile(values);
      if (normalized != null && !normalized.isBlank() && file != null && !file.isEmpty()) {
        files.put(normalized, file);
      }
    });
    if (files.isEmpty()) {
      throw new UploadValidationException("Upload requires a file asset");
    }

    List<AssetUpload> assets = files.entrySet().stream()
        .sorted(Comparator.comparingInt(entry -> assetSort(entry.getKey())))
        .map(entry -> {
          String assetKey = entry.getKey();
          Map<String, String> assetFields = new LinkedHashMap<>();
          String prefix = assetKey + ".";
          fields.forEach((key, value) -> {
            if (key.startsWith(prefix)) {
              assetFields.put(key.substring(prefix.length()), value);
            }
          });
          return new AssetUpload(assetKey, entry.getValue(), assetFields);
        })
        .toList();

    Map<String, String> componentFields = new LinkedHashMap<>();
    fields.forEach((key, value) -> {
      boolean belongsToAsset = assets.stream().anyMatch(asset -> key.startsWith(asset.key() + "."));
      if (!belongsToAsset) componentFields.put(key, value);
    });
    return new NormalizedUpload(componentFields, assets);
  }

  private static UploadFieldDefinition field(
      String name, String type, String description, boolean optional, String group) {
    return new UploadFieldDefinition(name, type, description, optional, group);
  }

  private static UploadDefinition singleAsset(String format) {
    return new UploadDefinition(format, false, List.of(),
        List.of(field("asset", "FILE", "Asset", false, null)));
  }

  private static UploadDefinition rawUpload() {
    return new UploadDefinition("raw", true,
        List.of(field("directory", "STRING", "Destination for uploaded files", false,
            "Component attributes")),
        List.of(
            field("filename", "STRING", "Filename", false, null),
            field("asset", "FILE", "Asset", false, null)));
  }

  private static UploadDefinition yumUpload() {
    return new UploadDefinition("yum", false,
        List.of(field("directory", "STRING", "Destination for uploaded files", true,
            "Component attributes")),
        List.of(
            field("filename", "STRING", "Filename", false, null),
            field("asset", "FILE", "Asset", false, null)));
  }

  private static String normalizeFormat(String format) {
    if (format == null) return "";
    return format.trim().toLowerCase(Locale.ROOT);
  }

  private static String formatLabel(RepositoryFormat format) {
    return switch (format) {
      case MAVEN2 -> "maven2";
      case NPM -> "npm";
      case OHPM -> "ohpm";
      case PYPI -> "pypi";
      case HELM -> "helm";
      case GO -> "go";
      case CARGO -> "cargo";
      case PUB -> "pub";
      case COMPOSER -> "composer";
      case DOCKER -> "docker";
      case NUGET -> "nuget";
      case RUBYGEMS -> "rubygems";
      case YUM -> "yum";
      case TERRAFORM -> "terraform";
      case SWIFT -> "swift";
      case ANSIBLEGALAXY -> "ansiblegalaxy";
      case CONDA -> "conda";
      case CONAN -> "conan";
      case APT -> "apt";
      case ALPINE -> "alpine";
      case R -> "r";
      case OPENVSX -> "openvsx";
      case GITLFS -> "gitlfs";
      case HUGGINGFACE -> "huggingface";
      case RAW -> "raw";
    };
  }

  private static String stripFormatPrefix(String format, String key) {
    if (key == null) return null;
    String prefix = format + ".";
    return key.startsWith(prefix) ? key.substring(prefix.length()) : key;
  }

  private static String firstValue(String[] values) {
    if (values == null || values.length == 0) return null;
    return values[0];
  }

  private static MultipartFile firstFile(List<MultipartFile> values) {
    if (values == null) return null;
    for (MultipartFile file : values) {
      if (file != null && !file.isEmpty()) return file;
    }
    return null;
  }

  private static int assetSort(String key) {
    if ("asset".equals(key)) return 0;
    if (key != null && key.startsWith("asset")) {
      try {
        return Integer.parseInt(key.substring("asset".length()));
      } catch (NumberFormatException ignored) {
      }
    }
    return 1000;
  }

  private static String requireField(Map<String, String> fields, String name) {
    String value = blankToNull(fields.get(name));
    if (value == null) {
      throw new UploadValidationException("Upload is missing field: " + name);
    }
    return value;
  }

  private static String requireAssetField(AssetUpload asset, String name) {
    String value = blankToNull(asset.fields().get(name));
    if (value == null) {
      throw new UploadValidationException("Upload asset is missing field: " + asset.key() + "." + name);
    }
    return value;
  }

  private static AssetUpload singleAsset(NormalizedUpload upload, String label) {
    if (upload.assets().size() != 1) {
      throw new UploadValidationException(label + " upload requires exactly one asset");
    }
    return upload.assets().getFirst();
  }

  private static AssetUpload asset(NormalizedUpload upload, String key, boolean optional) {
    AssetUpload result = upload.assets().stream()
        .filter(candidate -> key.equals(candidate.key()))
        .findFirst()
        .orElse(null);
    if (result == null && !optional) {
      throw new UploadValidationException("Upload is missing file: " + key);
    }
    return result;
  }

  private static byte[] bytes(AssetUpload asset, int limit) throws IOException {
    if (asset == null) {
      return null;
    }
    if (asset.file().getSize() > limit) {
      throw new UploadValidationException(
          asset.key() + " exceeds the " + displaySize(limit) + " size limit");
    }
    try (InputStream input = asset.file().getInputStream();
         java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
      byte[] buffer = new byte[16 * 1024];
      for (int count; (count = input.read(buffer)) >= 0;) {
        if (output.size() + count > limit) {
          throw new UploadValidationException(
              asset.key() + " exceeds the " + displaySize(limit) + " size limit");
        }
        output.write(buffer, 0, count);
      }
      return output.toByteArray();
    }
  }

  private static String displaySize(int bytes) {
    if (bytes % (1024 * 1024) == 0) {
      return (bytes / (1024 * 1024)) + " MiB";
    }
    return (bytes / 1024) + " KiB";
  }

  private static boolean utf8LengthExceeds(String value, int limit) {
    long bytes = 0L;
    for (int index = 0; index < value.length();) {
      int codePoint = value.codePointAt(index);
      bytes += codePoint <= 0x7f ? 1 : codePoint <= 0x7ff ? 2 : codePoint <= 0xffff ? 3 : 4;
      if (bytes > limit) {
        return true;
      }
      index += Character.charCount(codePoint);
    }
    return false;
  }

  private void ensureNoExistingAssets(RepositoryRuntime runtime, List<String> paths) {
    Set<String> seen = new LinkedHashSet<>();
    for (String path : paths) {
      if (!seen.add(path)) {
        throw new UploadValidationException("Upload contains duplicate asset path: " + path);
      }
      if (assetDao.findAssetByPath(runtime.id(), path).isPresent()) {
        throw new UploadValidationException("Asset already exists: " + path);
      }
    }
  }

  private static String normalizeExtension(String extension) {
    String result = extension.trim();
    while (result.startsWith(".")) result = result.substring(1);
    if (result.isBlank() || result.contains("/") || result.contains("\\")) {
      throw new UploadValidationException("Invalid Maven asset extension: " + extension);
    }
    return result;
  }

  private static void validateMavenSegment(String field, String value) {
    if (value == null || value.isBlank()
        || value.indexOf('\0') >= 0
        || value.contains("/")
        || value.contains("\\")
        || value.equals(".")
        || value.equals("..")
        || value.contains("..")) {
      throw new UploadValidationException("Invalid Maven " + field + ": " + value);
    }
  }

  private static String mavenPath(
      String groupId,
      String artifactId,
      String version,
      String classifier,
      String extension) {
    String filename = artifactId + "-" + version + (classifier == null ? "" : "-" + classifier) + "." + extension;
    return groupId.replace('.', '/') + "/" + artifactId + "/" + version + "/" + filename;
  }

  private static String contentType(String extension) {
    return switch (extension) {
      case "pom", "xml" -> MediaType.APPLICATION_XML_VALUE;
      case "jar" -> "application/java-archive";
      case "asc", "sha1", "sha256", "sha512", "md5" -> MediaType.TEXT_PLAIN_VALUE;
      default -> MediaType.APPLICATION_OCTET_STREAM_VALUE;
    };
  }

  private static boolean truthy(String value) {
    if (value == null) return false;
    return switch (value.trim().toLowerCase(Locale.ROOT)) {
      case "true", "1", "yes", "on" -> true;
      default -> false;
    };
  }

  private static String generatedPom(String groupId, String artifactId, String version, String packaging) {
    return """
        <project xmlns="http://maven.apache.org/POM/4.0.0" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
          <modelVersion>4.0.0</modelVersion>
          <groupId>%s</groupId>
          <artifactId>%s</artifactId>
          <version>%s</version>%s
        </project>
        """.formatted(
        xml(groupId),
        xml(artifactId),
        xml(version),
        packaging == null ? "" : "\n  <packaging>" + xml(packaging) + "</packaging>");
  }

  private static String xml(String value) {
    return value.replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;");
  }

  private static String originalFilename(MultipartFile file) {
    String name = file.getOriginalFilename();
    if (name == null || name.isBlank()) return "asset";
    int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
    return slash < 0 ? name : name.substring(slash + 1);
  }

  private static String rawPath(String directory, String filename) {
    String dir = directory == null ? "" : directory.trim().replaceAll("/+", "/");
    String file = filename == null ? "" : filename.trim().replaceAll("/+", "/");
    while (dir.startsWith("/")) dir = dir.substring(1);
    while (dir.endsWith("/")) dir = dir.substring(0, dir.length() - 1);
    while (file.startsWith("/")) file = file.substring(1);
    while (file.endsWith("/")) file = file.substring(0, file.length() - 1);
    if (file.isBlank()) {
      throw new UploadValidationException("Raw upload filename is required");
    }
    String path = dir.isBlank() ? file : dir + "/" + file;
    if (hasParentSegment(path)) {
      throw new UploadValidationException("Raw upload path cannot contain '..'");
    }
    return path;
  }

  private static boolean hasParentSegment(String path) {
    for (String segment : path.split("/")) {
      if ("..".equals(segment)) return true;
    }
    return false;
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  public record UploadResult(List<String> paths) {
    public String searchTerm() {
      if (paths == null || paths.isEmpty()) return "";
      String prefix = paths.getFirst();
      for (String path : paths) {
        int max = Math.min(prefix.length(), path.length());
        int i = 0;
        while (i < max && prefix.charAt(i) == path.charAt(i)) i++;
        prefix = prefix.substring(0, i);
        if (prefix.isEmpty()) return "";
      }
      return prefix;
    }
  }

  private record NormalizedUpload(Map<String, String> fields, List<AssetUpload> assets) {}

  private record AssetUpload(String key, MultipartFile file, Map<String, String> fields) {}

  private record ConanUploadAsset(String path, AssetUpload asset) {}

  private record MavenUploadItem(String path, String contentType, MultipartFile file, byte[] body) {}

  private record RawUploadItem(String path, MultipartFile file) {}
}
