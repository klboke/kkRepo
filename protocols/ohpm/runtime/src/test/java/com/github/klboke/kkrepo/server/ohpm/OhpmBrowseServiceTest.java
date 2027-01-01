package com.github.klboke.kkrepo.server.ohpm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.config.RepositoryUrlPrefix;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class OhpmBrowseServiceTest {
  @ParameterizedTest
  @ValueSource(strings = {"", "/tools/kkrepo"})
  void scopedDownloadsKeepThePackagePathUnderTheMountedRepository(String mount) {
    var service = new OhpmBrowseService(mock(AssetDao.class), new ObjectMapper());
    var hosted = mock(RepositoryRecord.class);
    when(hosted.type()).thenReturn(RepositoryType.HOSTED);
    when(hosted.name()).thenReturn("ohpm");
    var request = new MockHttpServletRequest();
    request.setContextPath(mount);
    new RepositoryUrlPrefix("/packages").onStartup(request.getServletContext());
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    try {
      assertEquals(mount + "/packages/ohpm/@scope/demo/-/@scope/demo-1.0.0.har",
          service.downloadUrl(hosted, hosted, "@scope/demo/1.0.0"));
    } finally {
      RequestContextHolder.resetRequestAttributes();
    }
  }
}
