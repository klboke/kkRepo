package com.github.klboke.kkrepo.server.routing.terraform;

import static com.github.klboke.kkrepo.server.support.ProtocolRequests.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.http.HttpMethod.*;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRequestAttributes;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.terraform.TerraformService;
import org.junit.jupiter.api.Test;

class TerraformProtocolHandlerTest {
  private static final String PATH = "v1/providers/acme/cloud/versions";
  private final RepositoryRuntime local = repository(RepositoryFormat.TERRAFORM, RepositoryType.HOSTED);
  private final TerraformService terraform = mock(TerraformService.class);
  private final TerraformProtocolHandler handler = new TerraformProtocolHandler(terraform, http());

  @Test
  void keepsTheUrlSegmentSeparateFromTheProviderPathAndIgnoresBlanks() throws Exception {
    var get = request(local, GET, PATH);
    servlet(get).setAttribute(RepositoryRequestAttributes.TERRAFORM_URL_TOKEN_SEGMENT, "segment");
    when(terraform.get(eq(local), argThat(path -> PATH.equals(path.rawPath())),
        eq(BASE_URL), eq("segment"), eq(false))).thenReturn(content("{}"));
    assertEquals("{}", body(handler.handle(get)));
    var head = request(local, HEAD, PATH);
    servlet(head).setAttribute(RepositoryRequestAttributes.TERRAFORM_URL_TOKEN_SEGMENT, "  ");
    when(terraform.get(eq(local), any(), eq(BASE_URL), isNull(), eq(true)))
        .thenReturn(RepositoryResponse.noBody(200, 2, "application/json", null, null));
    var response = handler.handle(head);
    assertEquals(2, response.getHeaders().getContentLength());
    assertNull(response.getBody());
  }

  @Test
  void rejectsUnsupportedMethodsWithoutCallingTheService() {
    var error = assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> handler.handle(request(local, DELETE, PATH)));
    assertEquals("Terraform client repository paths do not support DELETE", error.getMessage());
    assertThrows(RepositoryExceptions.MethodNotAllowed.class, () -> handler.handle(request(local, POST, PATH)));
    verifyNoInteractions(terraform);
  }
}
