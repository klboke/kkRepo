package com.github.klboke.kkrepo.server.security;

import static com.github.klboke.kkrepo.server.security.SecurityAttributeValues.asBoolean;
import static com.github.klboke.kkrepo.server.security.SecurityAttributeValues.asInteger;
import static com.github.klboke.kkrepo.server.security.SecurityAttributeValues.asString;
import static com.github.klboke.kkrepo.server.security.SecurityAttributeValues.blankToNull;
import static com.github.klboke.kkrepo.server.security.SecurityAttributeValues.copyMap;
import static com.github.klboke.kkrepo.server.security.SecurityAttributeValues.defaultString;
import static com.github.klboke.kkrepo.server.security.SecurityAttributeValues.firstNonBlank;
import static com.github.klboke.kkrepo.server.security.SecurityAttributeValues.firstPresent;
import static com.github.klboke.kkrepo.server.security.SecurityAttributeValues.putObject;
import static com.github.klboke.kkrepo.server.security.SecurityAttributeValues.putText;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityRealmRecord;
import com.github.klboke.kkrepo.server.runtime.security.SecurityValidationException;
import com.github.klboke.kkrepo.server.security.SecurityPayloads.LdapSettingsCommand;
import com.github.klboke.kkrepo.server.security.SecurityPayloads.LdapSettingsView;
import com.github.klboke.kkrepo.server.security.SecurityPayloads.OidcSettingsView;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Converts realm names, directory settings and provider views for the management API. */
final class SecurityRealmSettings {
  static final String DEFAULT_SOURCE = "Local";
  static final String PASSWORD_PLACEHOLDER = "********";
  static final String NEXUS_AUTHENTICATING_REALM = "NexusAuthenticatingRealm";
  static final String NEXUS_AUTHORIZING_REALM = "NexusAuthorizingRealm";
  static final String LDAP_REALM_ID = "ldap";
  static final String LDAP_REALM = "LdapRealm";
  static final String OIDC_REALM = "OidcRealm";
  static final Set<String> SUPPORTED_REALMS = Set.of("local", "ldap", "oidc");

  private SecurityRealmSettings() {}

  static void preserveRoleMappingSettings(Map<String, Object> attributes,
      Map<String, Object> previous, boolean configured) {
    attributes.remove(ExternalRoleMappings.MAPPINGS);
    if (previous.containsKey(ExternalRoleMappings.MAPPINGS)) {
      attributes.put(ExternalRoleMappings.MAPPINGS, previous.get(ExternalRoleMappings.MAPPINGS));
    }
    attributes.putIfAbsent(ExternalRoleMappings.LEGACY_MATCHING, configured);
    if (!(attributes.get(ExternalRoleMappings.LEGACY_MATCHING) instanceof Boolean)) {
      throw new SecurityValidationException("legacyRoleMatching must be a boolean");
    }
  }

  static Map<String, Object> realmListAttributes(Map<String, Object> attributes) {
    Map<String, Object> visible = new LinkedHashMap<>();
    if (attributes != null) {
      for (String key : List.of("source", "nexusRealm")) {
        if (attributes.get(key) instanceof String value) {
          visible.put(key, value);
        }
      }
    }
    return visible;
  }

  static OidcSettingsView toOidcSettingsView(SecurityRealmRecord record) {
    Map<String, Object> attributes = copyMap(record.attributes());
    String clientSecret = firstNonBlank(asString(firstPresent(attributes, "clientSecret", "client_secret"))) == null
        ? null
        : PASSWORD_PLACEHOLDER;
    attributes.remove("clientSecret");
    attributes.remove("client_secret");
    attributes.remove(ExternalRoleMappings.MAPPINGS);
    return new OidcSettingsView(
        record.realmId(),
      record.type(),
      record.name(),
      record.enabled(),
      record.priority(),
      normalizeSource(defaultString(asString(attributes.get("source")), "OIDC")),
      asString(firstPresent(attributes, "issuer", "issuerUri")),
      asString(firstPresent(attributes, "issuerUri", "issuer")),
      asString(firstPresent(attributes, "jwksUri", "jwks_url", "jwkSetUri")),
      asString(firstPresent(attributes, "audience", "clientId")),
      asString(firstPresent(attributes, "clientId", "audience")),
      clientSecret,
      asString(firstPresent(attributes, "authorizationEndpoint", "authorizationEndpointUri", "authorization_endpoint")),
      asString(firstPresent(attributes, "tokenEndpoint", "tokenEndpointUri", "token_endpoint")),
      asString(firstPresent(attributes, "redirectUri", "redirect_uri")),
      asString(firstPresent(attributes, "scopes", "scope")),
      asString(attributes.get("userIdClaim")),
      asString(attributes.get("firstNameClaim")),
      asString(attributes.get("lastNameClaim")),
      asString(attributes.get("emailClaim")),
      asString(attributes.get("groupsClaim")),
      asString(attributes.get("rolesClaim")),
      asInteger(attributes.get("clockSkewSeconds")),
        asInteger(attributes.get("jwksCacheSeconds")),
        attributes);
  }

  static LdapSettingsView toLdapSettingsView(SecurityRealmRecord record) {
    Map<String, Object> attributes = copyMap(record.attributes());
    attributes.remove(ExternalRoleMappings.MAPPINGS);
    Map<String, Object> urlParts = ldapUrlParts(asString(attributes.get("url")));
    String protocol = firstNonBlank(asString(attributes.get("protocol")), asString(urlParts.get("protocol")), "ldap");
    Integer port = asInteger(firstPresent(attributes, "port"));
    if (port == null) {
      port = asInteger(urlParts.get("port"));
    }
    String authPassword = firstNonBlank(asString(firstPresent(
        attributes,
        "authPassword",
        "managerPassword",
        "systemPassword",
        "bindPassword"))) == null ? null : PASSWORD_PLACEHOLDER;
    attributes.remove("authPassword");
    attributes.remove("managerPassword");
    attributes.remove("systemPassword");
    attributes.remove("bindPassword");
    return new LdapSettingsView(
        record.realmId(),
        record.type(),
        record.name(),
        record.enabled(),
        record.priority(),
        normalizeSource(defaultString(asString(attributes.get("source")), "LDAP")),
        asString(attributes.get("url")),
        protocol,
        firstNonBlank(asString(attributes.get("host")), asString(urlParts.get("host"))),
        port,
        asBoolean(attributes.get("useTrustStore")),
        firstNonBlank(asString(attributes.get("searchBase")), asString(urlParts.get("searchBase"))),
        asString(attributes.get("authScheme")),
        asString(attributes.get("authRealm")),
        asString(firstPresent(attributes, "authUsername", "managerDn", "systemUsername", "bindDn")),
        authPassword,
        asInteger(attributes.get("connectionTimeout")),
        asInteger(attributes.get("connectionRetryDelay")),
        asInteger(attributes.get("maxIncidentsCount")),
        asString(firstPresent(attributes, "userBaseDn", "userSearchBase")),
        asBoolean(attributes.get("userSubtree")),
        asString(attributes.get("userObjectClass")),
        asString(attributes.get("userLdapFilter")),
        asString(firstPresent(attributes, "userIdAttribute", "externalIdAttribute")),
        asString(firstPresent(attributes, "userRealNameAttribute", "firstNameAttribute")),
        asString(attributes.get("userMemberOfAttribute")),
        asString(firstPresent(attributes, "userEmailAddressAttribute", "emailAttribute")),
        asString(attributes.get("userPasswordAttribute")),
        asBoolean(attributes.get("ldapGroupsAsRoles")),
        asString(attributes.get("groupType")),
        asString(firstPresent(attributes, "groupBaseDn", "groupSearchBase")),
        asBoolean(attributes.get("groupSubtree")),
        asString(firstPresent(attributes, "groupIdAttribute", "groupNameAttribute")),
        asString(attributes.get("groupMemberAttribute")),
        asString(attributes.get("groupMemberFormat")),
        asString(attributes.get("groupObjectClass")),
        attributes);
  }

  private static void alias(Map<String, Object> values, String key, Object value) {
    String text = blankToNull(asString(value));
    if (text != null) {
      values.put(key, text);
    }
  }

  static Map<String, Object> ldapAttributes(
      LdapSettingsCommand command,
      Map<String, Object> existing) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    if (existing != null) {
      attributes.putAll(existing);
    }
    if (command.attributes() != null) {
      attributes.putAll(command.attributes());
    }
    attributes.put("source", normalizeSource(defaultString(command.source(), "LDAP")));
    attributes.put("nexusRealm", LDAP_REALM);
    Map<String, Object> previous = existing == null ? Map.of() : existing;
    preserveRoleMappingSettings(attributes, previous,
        firstPresent(previous, "url", "providerUrl", "host", "ldapConfigured") != null);
    attributes.put("ldapConfigured", true);
    putObject(attributes, "name", blankToNull(command.name()));
    putObject(attributes, "protocol", blankToNull(command.protocol()));
    putObject(attributes, "host", blankToNull(command.host()));
    putObject(attributes, "port", command.port());
    putObject(attributes, "useTrustStore", command.useTrustStore());
    putObject(attributes, "searchBase", blankToNull(command.searchBase()));
    putObject(attributes, "authScheme", blankToNull(command.authScheme()));
    putObject(attributes, "authRealm", blankToNull(command.authRealm()));
    putObject(attributes, "authUsername", blankToNull(command.authUsername()));
    putObject(attributes, "connectionTimeout", command.connectionTimeout());
    putObject(attributes, "connectionRetryDelay", command.connectionRetryDelay());
    putObject(attributes, "maxIncidentsCount", command.maxIncidentsCount());
    putObject(attributes, "userBaseDn", blankToNull(command.userBaseDn()));
    putObject(attributes, "userSubtree", command.userSubtree());
    putObject(attributes, "userObjectClass", blankToNull(command.userObjectClass()));
    putObject(attributes, "userLdapFilter", blankToNull(command.userLdapFilter()));
    putObject(attributes, "userIdAttribute", blankToNull(command.userIdAttribute()));
    putObject(attributes, "userRealNameAttribute", blankToNull(command.userRealNameAttribute()));
    putObject(attributes, "userMemberOfAttribute", blankToNull(command.userMemberOfAttribute()));
    putObject(attributes, "userEmailAddressAttribute", blankToNull(command.userEmailAddressAttribute()));
    putObject(attributes, "userPasswordAttribute", blankToNull(command.userPasswordAttribute()));
    putObject(attributes, "ldapGroupsAsRoles", command.ldapGroupsAsRoles());
    putObject(attributes, "groupType", blankToNull(command.groupType()));
    putObject(attributes, "groupBaseDn", blankToNull(command.groupBaseDn()));
    putObject(attributes, "groupSubtree", command.groupSubtree());
    putObject(attributes, "groupIdAttribute", blankToNull(command.groupIdAttribute()));
    putObject(attributes, "groupMemberAttribute", blankToNull(command.groupMemberAttribute()));
    putObject(attributes, "groupMemberFormat", blankToNull(command.groupMemberFormat()));
    putObject(attributes, "groupObjectClass", blankToNull(command.groupObjectClass()));

    String authPassword = blankToNull(command.authPassword());
    if (authPassword != null && !PASSWORD_PLACEHOLDER.equals(authPassword)) {
      attributes.put("authPassword", authPassword);
      attributes.put("managerPassword", authPassword);
      attributes.put("systemPassword", authPassword);
      attributes.put("bindPassword", authPassword);
    }

    boolean endpointChanged = command.protocol() != null
        || command.host() != null
        || command.port() != null
        || command.searchBase() != null;
    String url = blankToNull(command.url());
    if (url == null) {
      url = endpointChanged
          ? ldapUrl(attributes)
          : firstNonBlank(asString(attributes.get("url")), ldapUrl(attributes));
    }
    putText(attributes, "url", url);
    alias(attributes, "managerDn", firstPresent(attributes, "authUsername", "managerDn", "systemUsername", "bindDn"));
    alias(attributes, "systemUsername", firstPresent(attributes, "authUsername", "managerDn", "systemUsername", "bindDn"));
    alias(attributes, "bindDn", firstPresent(attributes, "authUsername", "managerDn", "systemUsername", "bindDn"));
    alias(attributes, "userSearchBase", firstPresent(attributes, "userBaseDn", "userSearchBase"));
    alias(attributes, "externalIdAttribute", firstPresent(attributes, "userIdAttribute", "externalIdAttribute"));
    alias(attributes, "firstNameAttribute", firstPresent(attributes, "userRealNameAttribute", "firstNameAttribute"));
    alias(attributes, "emailAttribute", firstPresent(attributes, "userEmailAddressAttribute", "emailAttribute"));
    alias(attributes, "groupSearchBase", firstPresent(attributes, "groupBaseDn", "groupSearchBase"));
    alias(attributes, "groupNameAttribute", firstPresent(attributes, "groupIdAttribute", "groupNameAttribute"));
    String filter = ldapUserSearchFilter(attributes);
    if (filter != null) {
      attributes.put("userSearchFilter", filter);
    }
    String groupFilter = ldapGroupSearchFilter(attributes);
    if (groupFilter != null) {
      attributes.put("groupSearchFilter", groupFilter);
    }
    Integer timeoutSeconds = asInteger(attributes.get("connectionTimeout"));
    if (timeoutSeconds != null) {
      attributes.put("timeoutMs", timeoutSeconds < 1000 ? timeoutSeconds * 1000 : timeoutSeconds);
    }
    if (blankToNull(asString(attributes.get("id"))) == null) {
      attributes.put("id", LDAP_REALM_ID);
    }
    if (blankToNull(asString(attributes.get("name"))) == null) {
      attributes.put("name", "LDAP");
    }
    return attributes;
  }

  private static String ldapUrl(Map<String, Object> attributes) {
    String host = blankToNull(asString(attributes.get("host")));
    if (host == null) {
      return null;
    }
    String protocol = defaultString(asString(attributes.get("protocol")), "ldap");
    Integer port = asInteger(attributes.get("port"));
    String searchBase = blankToNull(asString(attributes.get("searchBase")));
    return protocol + "://" + host + (port == null ? "" : ":" + port) + (searchBase == null ? "" : "/" + searchBase);
  }

  static Map<String, Object> ldapUrlParts(String url) {
    if (blankToNull(url) == null) {
      return Map.of();
    }
    try {
      java.net.URI uri = java.net.URI.create(url);
      Map<String, Object> parts = new LinkedHashMap<>();
      putObject(parts, "protocol", uri.getScheme());
      putObject(parts, "host", uri.getHost());
      if (uri.getPort() > 0) {
        parts.put("port", uri.getPort());
      }
      String path = blankToNull(uri.getPath());
      if (path != null) {
        parts.put("searchBase", path.startsWith("/") ? path.substring(1) : path);
      }
      return parts;
    } catch (IllegalArgumentException e) {
      return Map.of();
    }
  }

  private static String ldapUserSearchFilter(Map<String, Object> attributes) {
    String idAttribute = defaultString(asString(firstPresent(attributes, "userIdAttribute", "externalIdAttribute")), "uid");
    String objectClass = blankToNull(asString(attributes.get("userObjectClass")));
    String extra = blankToNull(asString(attributes.get("userLdapFilter")));
    String userFilter = "(" + idAttribute + "={0})";
    if (objectClass == null && extra == null) {
      return userFilter;
    }
    StringBuilder filter = new StringBuilder("(&");
    if (objectClass != null) {
      filter.append("(objectClass=").append(objectClass).append(")");
    }
    filter.append(userFilter);
    if (extra != null) {
      filter.append(extra);
    }
    filter.append(")");
    return filter.toString();
  }

  private static String ldapGroupSearchFilter(Map<String, Object> attributes) {
    if (!Boolean.TRUE.equals(asBoolean(attributes.get("ldapGroupsAsRoles")))) {
      return null;
    }
    if (!"static".equalsIgnoreCase(defaultString(asString(attributes.get("groupType")), "static"))) {
      return null;
    }
    String memberAttribute = defaultString(asString(attributes.get("groupMemberAttribute")), "member");
    String objectClass = blankToNull(asString(attributes.get("groupObjectClass")));
    String memberFilter = "(" + memberAttribute + "={1})";
    if (objectClass == null) {
      return memberFilter;
    }
    return "(&(objectClass=" + objectClass + ")" + memberFilter + ")";
  }

  static List<String> nexusRealmNames(SecurityRealmRecord record) {
    if ("local".equals(record.realmId())) {
      return List.of(NEXUS_AUTHENTICATING_REALM, NEXUS_AUTHORIZING_REALM);
    }
    return List.of(nexusRealmName(record));
  }

  static String nexusRealmName(SecurityRealmRecord record) {
    Object configured = record.attributes() == null ? null : record.attributes().get("nexusRealm");
    String nexusRealm = configured == null ? null : blankToNull(String.valueOf(configured));
    if (nexusRealm != null) {
      return nexusRealm;
    }
    return switch (record.realmId()) {
      case "local" -> NEXUS_AUTHENTICATING_REALM;
      case "ldap" -> LDAP_REALM;
      case "oidc" -> OIDC_REALM;
      default -> record.realmId();
    };
  }

  static String internalRealmIdForNexusRealm(String realmName) {
    String normalized = blankToNull(realmName);
    if (normalized == null) {
      return null;
    }
    if ("local".equalsIgnoreCase(normalized)
        || NEXUS_AUTHENTICATING_REALM.equals(normalized)
        || NEXUS_AUTHORIZING_REALM.equals(normalized)) {
      return "local";
    }
    if ("ldap".equalsIgnoreCase(normalized) || LDAP_REALM.equals(normalized)) {
      return "ldap";
    }
    if ("oidc".equalsIgnoreCase(normalized) || OIDC_REALM.equals(normalized)) {
      return "oidc";
    }
    return normalized.toLowerCase(Locale.ROOT);
  }

  static String normalizeSource(String source) {
    String normalized = defaultString(source, DEFAULT_SOURCE);
    if ("nexus".equalsIgnoreCase(normalized)
        || "local".equalsIgnoreCase(normalized)
        || "default".equalsIgnoreCase(normalized)
        || NEXUS_AUTHENTICATING_REALM.equalsIgnoreCase(normalized)
        || NEXUS_AUTHORIZING_REALM.equalsIgnoreCase(normalized)) {
      return DEFAULT_SOURCE;
    }
    if ("ldap".equalsIgnoreCase(normalized) || LDAP_REALM.equalsIgnoreCase(normalized)) {
      return "LDAP";
    }
    if ("oidc".equalsIgnoreCase(normalized) || OIDC_REALM.equalsIgnoreCase(normalized)) {
      return "OIDC";
    }
    return normalized;
  }

  static void validateAnonymousRealmName(String realmName) {
    String realmId = internalRealmIdForNexusRealm(realmName);
    if (realmId == null || !SUPPORTED_REALMS.contains(realmId)) {
      throw new SecurityValidationException("Realm does not exist: " + realmName);
    }
  }

  static LdapSettingsCommand emptyLdapSettingsCommand() {
    return new LdapSettingsCommand(
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null);
  }
}
