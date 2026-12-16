package com.github.klboke.kkrepo.server.routing.alpine;

import static com.github.klboke.kkrepo.server.support.ProtocolRequests.http;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.repository;
import static com.github.klboke.kkrepo.server.support.ProtocolRequests.request;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.server.alpine.AlpineService;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.support.PackageRouteAssertions;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

class AlpineProtocolHandlerTest {
  private final RepositoryRuntime runtime = repository(RepositoryFormat.ALPINE, RepositoryType.PROXY);
  private final AlpineService service = mock(AlpineService.class);
  private final AlpineProtocolHandler handler = new AlpineProtocolHandler(service, http());

  @Test
  void appliesByteRangesToPackagesAndReturnsCompleteMetadata() throws Exception {
    PackageRouteAssertions.verifyRanges(handler, service, runtime,
        "v3.20/main/x86_64/demo-1.0-r0.apk", "v3.20/main/x86_64/APKINDEX.tar.gz");
  }

  @Test
  void rejectsProxyPublicationBeforeDispatch() {
    assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> handler.handle(request(runtime, HttpMethod.POST, "")));
    assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> handler.handle(request(runtime, HttpMethod.PATCH, "")));
    verifyNoInteractions(service);
  }
}
