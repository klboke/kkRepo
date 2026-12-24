package com.github.klboke.kkrepo.server.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityAnonymousConfigRecord;
import com.github.klboke.kkrepo.server.runtime.security.SecurityValidationException;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class AnonymousSourcesTest {
  static MockHttpServletRequest request(String peer, String trusted, String... headers) throws Exception {
    var request = new MockHttpServletRequest();
    request.setRemoteAddr(peer);
    for (String header : headers) request.addHeader("X-Forwarded-For", header);
    new ClientAddressFilter(new ForwardedHeaderPolicy(trusted))
        .doFilter(request, new MockHttpServletResponse(), (req, res) -> {});
    return request;
  }

  private AnonymousSources policy(String... entries) {
    return AnonymousSources.compile(new SecurityAnonymousConfigRecord(
        true, "Local", "guest", "local", List.of(entries)));
  }

  @Test
  void matchesOnlyTheCorrectAddressFamilyAndPrefix() throws Exception {
    var sources = policy("192.0.2.0/25", "198.51.100.7", "2001:db8::/33", "::1");
    assertTrue(sources.allows(request("192.0.2.127", "")));
    assertFalse(sources.allows(request("192.0.2.128", "")));
    assertTrue(sources.allows(request("::ffff:198.51.100.7", "")));
    assertTrue(sources.allows(request("0:0:0:0:0:0:0:1", "")));
    assertTrue(sources.allows(request("2001:db8:7fff::2", "")));
    assertFalse(sources.allows(request("2001:db8:8000::2", "")));
    assertFalse(policy("::/0").allows(request("198.51.100.7", "")));
    assertFalse(policy("0.0.0.0/0").allows(request("unknown", "")));
    assertFalse(sources.allows(new MockHttpServletRequest()));
    assertTrue(policy().allows(new MockHttpServletRequest()));
  }

  @Test
  void resolvesOnlyTrustedForwardingAndNeverAuthorizesTheFallbackPeer() throws Exception {
    String proxy = "10.1.0.2";
    String trusted = "10.1.0.0/24";
    var sources = policy("192.0.2.0/24", trusted);
    assertTrue(sources.allows(request(proxy, trusted, "192.0.2.8", "10.1.0.3")));
    assertFalse(sources.allows(request("198.51.100.1", trusted, "192.0.2.8")));
    assertFalse(sources.allows(request(proxy, trusted, "192.0.2.8, 198.51.100.1", "10.1.0.3")));
    assertFalse(sources.allows(request(proxy, trusted)));
    assertFalse(sources.allows(request(proxy, trusted, "10.1.0.3")));
    assertFalse(sources.allows(request(proxy, trusted, "192.0.2.8, invalid")));
    assertFalse(sources.allows(request(proxy, trusted, "192.0.2.8, ")));
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {" ", "localhost", "127.1", "127.0.0.01", "192.0.2.1:80", "10.1.0.0/-1",
      "10.1.0.0/33", "10.1.0.0/1/2", "::/129", "fe80::1%1", "[::1]", "::ffff:10.0.0.0/16"})
  void rejectsInvalidEntriesInsteadOfDroppingRestrictions(String invalid) {
    var error = assertThrows(SecurityValidationException.class,
        () -> AnonymousSources.validate(java.util.Arrays.asList("127.0.0.1", invalid)));
    assertTrue(error.getMessage().contains("entry 2"));
  }

  @Test
  void boundsTheListAndDistinguishesOmissionFromClearing() {
    assertNull(AnonymousSources.validate(null));
    assertEquals(List.of(), AnonymousSources.validate(List.of()));
    assertEquals(List.of("127.0.0.1", "::1"), AnonymousSources.validate(List.of(" 127.0.0.1 ", "::1", "::1")));
    assertThrows(SecurityValidationException.class,
        () -> AnonymousSources.validate(Collections.nCopies(257, "::1")));
  }
}
