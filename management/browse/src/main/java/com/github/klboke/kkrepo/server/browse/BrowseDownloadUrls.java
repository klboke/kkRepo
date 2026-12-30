package com.github.klboke.kkrepo.server.browse;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.server.config.RepositoryUrlPrefix;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import java.nio.charset.StandardCharsets;
import org.springframework.web.util.UriUtils;

final class BrowseDownloadUrls {
  private BrowseDownloadUrls() {
  }

  static String asset(RepositoryRecord visible, String path) {
    String prefix = RepositoryUrlPrefix.currentPath() + visible.name() + "/";
    return prefix + encodePath(visible.format(), path);
  }

  /**
   * Maven requests are percent-decoded once, so a link must encode the stored path. The other
   * formats keep the stored path as is: most of them look assets up by the raw request path.
   */
  static String encodePath(RepositoryFormat format, String path) {
    if (format == RepositoryFormat.WINGET) return UriUtils.encodePath(path, StandardCharsets.UTF_8);
    return format == RepositoryFormat.MAVEN2 ? UriUtils.encodePath(path, StandardCharsets.UTF_8) : path;
  }
}
