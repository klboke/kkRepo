package com.github.klboke.kkrepo.admin.ui;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import org.junit.jupiter.api.Test;

class AdminApiKeysTokenDomainContractTest {
  /**
   * The repository guide documents publishing with an {@code OpenVsxToken}; the shared domain
   * picker of the Admin API Keys form must offer it, or the token cannot be created by hand.
   */
  @Test
  void apiKeysFormOffersTheOpenVsxTokenDomain() throws IOException {
    String index = resource("/META-INF/resources/admin/index.html");

    assertTrue(index.contains("id=\"security-api-key-domain\""));
    assertTrue(index.contains("<option value=\"OpenVsxToken\">OpenVsxToken</option>"));
  }

  private String resource(String path) throws IOException {
    try (InputStream stream = getClass().getResourceAsStream(path)) {
      return new String(Objects.requireNonNull(stream).readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
