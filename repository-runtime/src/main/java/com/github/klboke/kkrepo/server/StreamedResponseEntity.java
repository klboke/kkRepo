package com.github.klboke.kkrepo.server;

import java.io.IOException;
import java.io.OutputStream;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * Streamed response of an endpoint that also returns buffered bodies.
 *
 * <p>Spring MVC selects async streaming from the declared {@code ResponseEntity<StreamingResponseBody>}
 * or from the runtime type of the returned value. An endpoint declaring {@code ResponseEntity<?>}
 * reaches it only through the latter, hence the second interface; Spring still takes the status,
 * headers and body from the {@link ResponseEntity}. Buffered responses keep completing on the
 * request thread.
 */
final class StreamedResponseEntity extends ResponseEntity<StreamingResponseBody>
    implements StreamingResponseBody {

  private StreamedResponseEntity(ResponseEntity<?> response, StreamingResponseBody body) {
    super(body, response.getHeaders(), response.getStatusCode());
  }

  /** {@code response} itself unless its body is streamed. */
  static ResponseEntity<?> adapt(ResponseEntity<?> response) {
    return response.getBody() instanceof StreamingResponseBody body
        ? new StreamedResponseEntity(response, body) : response;
  }

  @Override
  public void writeTo(OutputStream output) throws IOException {
    getBody().writeTo(output);
  }
}
