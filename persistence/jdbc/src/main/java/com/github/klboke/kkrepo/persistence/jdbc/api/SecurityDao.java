package com.github.klboke.kkrepo.persistence.jdbc.api;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.ApiKeyRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityAnonymousConfigRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityPrivilegeRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityRealmRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityRepositoryTargetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityRoleRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityUserRecord;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface SecurityDao {
  enum ObjectType { USER, ROLE, PRIVILEGE, API_KEY }

  /** Natural keys only. Migration validation never needs a password hash or token material. */
  record ObjectKey(ObjectType type, String id, String source, String domain) {}

  default List<ObjectKey> missingObjects(List<ObjectKey> keys) {
    return keys.stream().filter(key -> switch (key.type()) {
      case USER -> findUser(key.source(), key.id()).isEmpty();
      case ROLE -> findRole(key.id()).isEmpty();
      case PRIVILEGE -> findPrivilege(key.id()).isEmpty();
      case API_KEY -> findApiKey(key.domain(), key.source(), key.id()).isEmpty();
    }).toList();
  }

  long insertUser(SecurityUserRecord record);

  void updateUser(SecurityUserRecord record);

  void updatePasswordHash(String source, String userId, String passwordHash);

  Optional<SecurityUserRecord> findUser(String source, String userId);

  List<SecurityUserRecord> listUsers();

  int deleteUser(String source, String userId);

  void upsertRole(SecurityRoleRecord record);

  Optional<SecurityRoleRecord> findRole(String roleId);

  List<SecurityRoleRecord> listRoles();

  int deleteRole(String roleId);

  void removeRoleReferences(String roleId);

  void upsertPrivilege(SecurityPrivilegeRecord record);

  void insertPrivilegeIfAbsent(SecurityPrivilegeRecord record);

  Optional<SecurityPrivilegeRecord> findPrivilege(String privilegeId);

  List<SecurityPrivilegeRecord> listPrivileges();

  List<SecurityPrivilegeRecord> listPrivilegesForRoles(List<String> roleIds);

  int deletePrivilege(String privilegeId);

  void removePrivilegeReferences(String privilegeId);

  /**
   * Replace a privilege, identifier included, and keep every role grant. Runs in the caller's
   * transaction and merges with an existing privilege that already uses the new identifier.
   */
  void replacePrivilege(String privilegeId, SecurityPrivilegeRecord replacement);

  void assignRole(long userNumericId, String roleId);

  void replaceUserRoles(long userNumericId, List<String> roleIds);

  List<String> listUserRoleIds(long userNumericId);

  List<String> listUserRoleIds(String source, String userId);

  void grantPrivilege(String roleId, String privilegeId);

  void replaceRolePrivileges(String roleId, List<String> privilegeIds);

  List<String> listRolePrivilegeIds(String roleId);

  void inheritRole(String roleId, String childRoleId);

  void replaceRoleInheritance(String roleId, List<String> childRoleIds);

  List<String> listRoleChildIds(String roleId);

  List<SecurityRealmRecord> listRealms();

  Optional<SecurityRealmRecord> findRealm(String realmId);

  Optional<SecurityRealmRecord> findRealmForUpdate(String realmId);

  void upsertRealm(SecurityRealmRecord record);

  void updateRealmConfig(List<String> activeRealmIds);

  Optional<SecurityAnonymousConfigRecord> findAnonymousConfig();

  /** Recheck the live anonymous identity and user without reloading the catalog's source rules. */
  default Optional<SecurityUserRecord> findUserForAnonymousAccount(
      String source, String userId, SecurityAnonymousConfigRecord expected) {
    return findAnonymousConfig()
        .filter(SecurityAnonymousConfigRecord::enabled)
        .filter(row -> expected.matchesEnabledAccount(row.userSource(), row.userId(), row.realmName()))
        .flatMap(ignored -> findUser(source, userId));
  }

  void upsertAnonymousConfig(SecurityAnonymousConfigRecord record);

  /** Update activation, user ID and optional networks. Preserve the existing source and realm. */
  void upsertAnonymousAccount(SecurityAnonymousConfigRecord record);

  List<SecurityRepositoryTargetRecord> listRepositoryTargets();

  Optional<SecurityRepositoryTargetRecord> findRepositoryTarget(String targetId);

  /** Inserts a new target; a duplicate identity must fail without updating the existing target. */
  default void insertRepositoryTarget(SecurityRepositoryTargetRecord record) {
    throw new UnsupportedOperationException("Atomic target creation is not implemented");
  }

  void upsertRepositoryTarget(SecurityRepositoryTargetRecord record);

  int deleteRepositoryTarget(String targetId);

  List<ApiKeyRecord> listApiKeys();

  List<ApiKeyRecord> listApiKeysForOwner(String ownerSource, String ownerUserId);

  Optional<ApiKeyRecord> findApiKey(long id);

  Optional<ApiKeyRecord> findApiKeyForOwner(long id, String ownerSource, String ownerUserId);

  Optional<ApiKeyRecord> findApiKey(String domain, String ownerSource, String ownerUserId);

  Optional<ApiKeyRecord> findApiKeyByHash(String apiKeyHash);

  Optional<ApiKeyRecord> findApiKeyByDomainAndHash(String domain, String apiKeyHash);

  /** Atomically inserts a key. A conflicting key is left intact. */
  boolean insertApiKeyIfAbsent(ApiKeyRecord record);

  void upsertApiKey(ApiKeyRecord record);

  int deleteApiKey(long id);

  int deleteApiKey(String domain, String ownerSource, String ownerUserId);

  int deleteApiKeysForOwner(String ownerSource, String ownerUserId);

  void markApiKeyUsed(long id, LocalDateTime usedAt);
}
