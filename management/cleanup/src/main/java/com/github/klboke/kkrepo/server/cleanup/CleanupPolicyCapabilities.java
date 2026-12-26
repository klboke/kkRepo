package com.github.klboke.kkrepo.server.cleanup;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.protocol.ansible.AnsibleGalaxyVersions;
import com.github.klboke.kkrepo.protocol.apt.DebianVersions;
import com.github.klboke.kkrepo.protocol.alpine.AlpineVersions;
import com.github.klboke.kkrepo.protocol.cargo.CargoVersions;
import com.github.klboke.kkrepo.protocol.conda.CondaVersions;
import com.github.klboke.kkrepo.protocol.conan.ConanVersions;
import com.github.klboke.kkrepo.protocol.goartifact.GoVersions;
import com.github.klboke.kkrepo.protocol.maven.metadata.MavenVersionComparator;
import com.github.klboke.kkrepo.protocol.pub.PubVersions;
import com.github.klboke.kkrepo.protocol.r.RVersions;
import com.github.klboke.kkrepo.protocol.swift.SwiftVersions;
import com.github.klboke.kkrepo.protocol.terraform.TerraformVersions;
import com.github.klboke.kkrepo.protocol.helm.HelmIndex;
import com.github.klboke.kkrepo.protocol.nuget.NugetVersions;
import com.github.klboke.kkrepo.protocol.pypi.PypiVersions;
import java.util.Comparator;
import java.util.regex.Pattern;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

@Component
public class CleanupPolicyCapabilities {
  private final Map<RepositoryFormat, Comparator<String>> versionComparators;

  public CleanupPolicyCapabilities() {
    EnumMap<RepositoryFormat, Comparator<String>> comparators =
        new EnumMap<>(RepositoryFormat.class);
    comparators.put(RepositoryFormat.NPM, Comparator.comparing(CleanupPolicyCapabilities::npmVersion, SwiftVersions.COMPARATOR));
    comparators.put(RepositoryFormat.HELM, Comparator.comparing(HelmIndex::canonicalChartVersion, SwiftVersions.COMPARATOR));
    comparators.put(RepositoryFormat.PYPI, PypiVersions::compare);
    comparators.put(RepositoryFormat.NUGET, Comparator.comparing(CleanupPolicyCapabilities::nugetVersion, NugetVersions::compare));
    comparators.put(RepositoryFormat.MAVEN2, MavenVersionComparator.INSTANCE);
    comparators.put(RepositoryFormat.CARGO, CargoVersions::compare);
    comparators.put(RepositoryFormat.GO, GoVersions.COMPARATOR);
    comparators.put(RepositoryFormat.PUB, PubVersions.COMPARATOR);
    comparators.put(RepositoryFormat.TERRAFORM, TerraformVersions.comparator());
    comparators.put(RepositoryFormat.SWIFT, SwiftVersions.COMPARATOR);
    comparators.put(RepositoryFormat.ANSIBLEGALAXY, AnsibleGalaxyVersions.COMPARATOR);
    comparators.put(RepositoryFormat.CONDA, CondaVersions.COMPARATOR);
    comparators.put(RepositoryFormat.CONAN, ConanVersions.comparator());
    comparators.put(RepositoryFormat.APT, DebianVersions::compare);
    comparators.put(RepositoryFormat.ALPINE, AlpineVersions.COMPARATOR);
    comparators.put(RepositoryFormat.R, RVersions.COMPARATOR);
    this.versionComparators = Map.copyOf(comparators);
  }

  public List<FormatCapability> all() {
    return java.util.Arrays.stream(RepositoryFormat.values())
        .map(format -> new FormatCapability(
            format,
            supportsExecute(format),
            supportsRetainCount(format),
            supportsLastDownloaded(format),
            supportsExecute(format), supportsReleaseType(format)))
        .toList();
  }

  public Optional<Comparator<String>> versionComparator(RepositoryFormat format) {
    if (format == RepositoryFormat.MAVEN2) return Optional.of(MavenVersionComparator.forBatch());
    return Optional.ofNullable(versionComparators.get(format));
  }

  public boolean supportsRetainCount(RepositoryFormat format) {
    return format == RepositoryFormat.DOCKER || versionComparators.containsKey(format);
  }

  private static final Pattern NUGET_VERSION = Pattern.compile(
      "[0-9]+(?:\\.[0-9]+){0,3}(?:-[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)?(?:\\+[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)?");

  private static String nugetVersion(String value) {
    if (!NUGET_VERSION.matcher(value).matches()) throw new IllegalArgumentException("Invalid NuGet version");
    return value;
  }

  private static String npmVersion(String value) {
    return SwiftVersions.require(value.startsWith("v") ? value.substring(1) : value);
  }

  public boolean supportsReleaseType(RepositoryFormat format) {
    return switch (format) {
      case NPM, HELM, NUGET, PYPI -> true;
      default -> false;
    };
  }

  static boolean isPrerelease(RepositoryFormat format, String version) {
    return switch (format) {
      case NPM -> SwiftVersions.isPrerelease(npmVersion(version));
      case HELM -> SwiftVersions.isPrerelease(HelmIndex.canonicalChartVersion(version));
      case NUGET -> NugetVersions.withoutBuild(nugetVersion(version)).contains("-");
      case PYPI -> PypiVersions.isPrerelease(version);
      default -> throw new IllegalArgumentException("unsupported release type for " + format);
    };
  }

  public boolean supportsLastDownloaded(RepositoryFormat format) {
    return supportsCleanup(format);
  }

  public boolean supportsExecute(RepositoryFormat format) {
    return supportsCleanup(format);
  }

  private static boolean supportsCleanup(RepositoryFormat format) {
    return format != RepositoryFormat.GITLFS
        && format != RepositoryFormat.OHPM
        && format != RepositoryFormat.WINGET;
  }

  public record FormatCapability(
      RepositoryFormat format,
      boolean tryRunSupported,
      boolean retainCountSupported,
      boolean lastDownloadedSupported,
      boolean executeSupported,
      boolean releaseTypeSupported) {
  }
}
