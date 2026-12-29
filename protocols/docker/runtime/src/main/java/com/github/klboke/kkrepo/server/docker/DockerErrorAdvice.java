package com.github.klboke.kkrepo.server.docker;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.github.klboke.kkrepo.protocol.docker.DockerConstants;
import com.github.klboke.kkrepo.protocol.docker.DockerProtocolException;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(assignableTypes = {
    DockerRegistryController.class,
    DockerTokenController.class
})
public class DockerErrorAdvice {
  private static final ObjectWriter ERROR_WRITER = new ObjectMapper().writer();

  // Filter failures never reach MVC exception handlers. Keep the same Registry JSON envelope.
  static void writeError(HttpServletResponse response, DockerProtocolException e) throws IOException {
    response.setHeader(DockerConstants.API_VERSION_HEADER, DockerConstants.API_VERSION);
    response.setStatus(e.status());
    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
    response.getOutputStream().write(ERROR_WRITER.writeValueAsBytes(body(e)));
  }

  @ExceptionHandler(DockerProtocolException.class)
  public ResponseEntity<Map<String, Object>> dockerError(DockerProtocolException e) {
    return ResponseEntity.status(e.status())
        .header(DockerConstants.API_VERSION_HEADER, DockerConstants.API_VERSION)
        .contentType(MediaType.APPLICATION_JSON)
        .body(body(e));
  }

  private static Map<String, Object> body(DockerProtocolException e) {
    return Map.of("errors", List.of(Map.of(
        "code", e.code().name(),
        "message", e.getMessage())));
  }
}
