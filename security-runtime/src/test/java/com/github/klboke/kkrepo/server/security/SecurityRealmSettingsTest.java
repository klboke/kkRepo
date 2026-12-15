package com.github.klboke.kkrepo.server.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityRealmRecord;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SecurityRealmSettingsTest {
  @Test
  void mapsBuiltinRealmNamesAndKeepsExtensionNames() {
    assertEquals("NexusAuthenticatingRealm", SecurityRealmSettings.nexusRealmName(realm("local")));
    assertEquals("LdapRealm", SecurityRealmSettings.nexusRealmName(realm("ldap")));
    assertEquals("OidcRealm", SecurityRealmSettings.nexusRealmName(realm("oidc")));
    assertEquals("extension", SecurityRealmSettings.nexusRealmName(realm("extension")));
    assertEquals("Custom", SecurityRealmSettings.normalizeSource(" Custom "));
    assertNull(SecurityRealmSettings.internalRealmIdForNexusRealm(" "));
    assertEquals("oidc", SecurityRealmSettings.internalRealmIdForNexusRealm("OidcRealm"));
  }

  @Test
  void supportsTypedAndLegacyStringAttributes() {
    assertNull(SecurityAttributeValues.firstPresent(null, "group"));
    assertNull(SecurityAttributeValues.firstNonBlank((String[]) null));
    assertEquals(List.of("a", "b"), SecurityAttributeValues.stringList("a, , b"));
    assertEquals(List.of(), SecurityAttributeValues.stringList(0));
    assertEquals(389, SecurityAttributeValues.asInteger(" 389 "));
    assertNull(SecurityAttributeValues.asInteger("unknown"));
    assertTrue(SecurityAttributeValues.asBoolean(1));
    assertFalse(SecurityAttributeValues.asBoolean(0));
    assertTrue(SecurityAttributeValues.asBoolean(" true "));
  }

  @Test
  void readsLdapConnectionAttributesWhenTheUrlIsUsable() {
    assertEquals(Map.of("protocol", "ldap", "host", "directory.example.org", "port", 389,
        "searchBase", "dc=example"), SecurityRealmSettings.ldapUrlParts("ldap://directory.example.org:389/dc=example"));
    assertEquals(Map.of(), SecurityRealmSettings.ldapUrlParts("not a URI"));
  }

  private static SecurityRealmRecord realm(String id) {
    return new SecurityRealmRecord(1L, id, id, id, true, 1, Map.of());
  }
}
