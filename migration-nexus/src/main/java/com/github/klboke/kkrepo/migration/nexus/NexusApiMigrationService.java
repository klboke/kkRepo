package com.github.klboke.kkrepo.migration.nexus;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryAttributes;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryRecipe;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.core.security.EncryptionSecrets;
import com.github.klboke.kkrepo.core.security.OpenPgpKeyIds;
import com.github.klboke.kkrepo.core.security.SecretCipher;
import com.github.klboke.kkrepo.core.security.TerraformSigningKeyMaterial;
import com.github.klboke.kkrepo.migration.nexus.NexusRestClient.NexusInventory;
import com.github.klboke.kkrepo.migration.nexus.NexusRestClient.RepositoryDocument;
import com.github.klboke.kkrepo.migration.nexus.MigrationPlanBuilder.MigrationScope;
import com.github.klboke.kkrepo.migration.nexus.NexusMigrationPlan.NexusMigrationPlanItem;
import com.github.klboke.kkrepo.migration.nexus.NexusMigrationPlan.SupportStatus;
import com.github.klboke.kkrepo.migration.nexus.security.NexusSecurityExport;
import com.github.klboke.kkrepo.migration.nexus.security.NexusSecurityExportReader;
import com.github.klboke.kkrepo.migration.nexus.security.NexusSecurityMigrationBatch;
import com.github.klboke.kkrepo.migration.nexus.security.NexusSecurityMigrationResult;
import com.github.klboke.kkrepo.migration.nexus.security.NexusSecurityMigrationService;
import com.github.klboke.kkrepo.migration.nexus.security.NexusSecurityRecordMapper;
import com.github.klboke.kkrepo.migration.nexus.security.NexusSecurityRecordMapper.NexusContentSelector;
import com.github.klboke.kkrepo.migration.nexus.security.NexusSecurityRecordMapper.NexusRole;
import com.github.klboke.kkrepo.migration.nexus.security.NexusSecurityRecordMapper.NexusUserRoleMapping;
import com.github.klboke.kkrepo.migration.nexus.security.NexusSecurityMigrationWriter;
import com.github.klboke.kkrepo.migration.nexus.security.NexusUserTokenReport;
import com.github.klboke.kkrepo.persistence.jdbc.api.BlobStoreDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.MigrationJobDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RoutingRuleDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao.ObjectKey;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao.ObjectType;
import com.github.klboke.kkrepo.persistence.jdbc.api.TerraformRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.BlobStoreRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.Provider;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiPredicate;
import java.util.function.Supplier;
import org.bouncycastle.bcpg.ArmoredOutputStream;
import org.bouncycastle.openpgp.PGPSecretKey;
import org.bouncycastle.openpgp.PGPSecretKeyRing;
import org.bouncycastle.openpgp.PGPSecretKeyRingCollection;
import org.bouncycastle.openpgp.PGPUtil;
import org.bouncycastle.openpgp.operator.jcajce.JcaKeyFingerprintCalculator;
import org.bouncycastle.openpgp.operator.jcajce.JcePBESecretKeyDecryptorBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

public class NexusApiMigrationService {
  private static final String DEFAULT_NEXUS_VERSION = "3.29.2-02";

  private final ObjectMapper objectMapper;
  private final BlobStoreDao blobStoreDao;
  private final BiPredicate<BlobStoreRecord, BlobStoreRecord> sameBackend;
  private final RepositoryDao repositoryDao;
  private final SecurityDao securityDao;
  private final MigrationJobDao migrationJobDao;
  private final NexusSecurityMigrationWriter securityWriter;
  private final TerraformRegistryDao terraformRegistry;
  private final NexusRoutingRuleMigration routingRules;
  // The server controller constructs this service directly, so transaction annotations would not
  // be intercepted by a Spring proxy. Keep the atomic migration boundary explicit instead.
  private final TransactionTemplate migrationTransaction;
  private final TransactionTemplate jobTransaction;

  public NexusApiMigrationService(
      ObjectMapper objectMapper,
      BlobStoreDao blobStoreDao,
      RepositoryDao repositoryDao,
      SecurityDao securityDao,
      MigrationJobDao migrationJobDao,
      NexusSecurityMigrationWriter securityWriter) {
    this(objectMapper, blobStoreDao, repositoryDao, securityDao, migrationJobDao, securityWriter, null);
  }

  public NexusApiMigrationService(
      ObjectMapper objectMapper,
      BlobStoreDao blobStoreDao,
      RepositoryDao repositoryDao,
      SecurityDao securityDao,
      MigrationJobDao migrationJobDao,
      NexusSecurityMigrationWriter securityWriter,
      TerraformRegistryDao terraformRegistry) {
    this(
        objectMapper,
        blobStoreDao,
        repositoryDao,
        securityDao,
        migrationJobDao,
        securityWriter,
        terraformRegistry,
        null);
  }

  public NexusApiMigrationService(
      ObjectMapper objectMapper,
      BlobStoreDao blobStoreDao,
      RepositoryDao repositoryDao,
      SecurityDao securityDao,
      MigrationJobDao migrationJobDao,
      NexusSecurityMigrationWriter securityWriter,
      TerraformRegistryDao terraformRegistry,
      PlatformTransactionManager transactionManager) {
    this(objectMapper, blobStoreDao, repositoryDao, securityDao, migrationJobDao, securityWriter,
        terraformRegistry, transactionManager, null);
  }

  public NexusApiMigrationService(
      ObjectMapper objectMapper, BlobStoreDao blobStoreDao, RepositoryDao repositoryDao,
      SecurityDao securityDao, MigrationJobDao migrationJobDao, NexusSecurityMigrationWriter securityWriter,
      TerraformRegistryDao terraformRegistry, PlatformTransactionManager transactionManager, RoutingRuleDao ruleDao) {
    this(objectMapper, blobStoreDao, repositoryDao, securityDao, migrationJobDao, securityWriter,
        terraformRegistry, transactionManager, ruleDao, BlobStoreRecord::hasSameBackend);
  }

  public NexusApiMigrationService(
      ObjectMapper objectMapper, BlobStoreDao blobStoreDao, RepositoryDao repositoryDao,
      SecurityDao securityDao, MigrationJobDao migrationJobDao, NexusSecurityMigrationWriter securityWriter,
      TerraformRegistryDao terraformRegistry, PlatformTransactionManager transactionManager, RoutingRuleDao ruleDao,
      BiPredicate<BlobStoreRecord, BlobStoreRecord> sameBackend) {
    this.sameBackend = sameBackend;
    this.routingRules = new NexusRoutingRuleMigration(ruleDao, repositoryDao);
    this.objectMapper = objectMapper;
    this.blobStoreDao = blobStoreDao;
    this.repositoryDao = repositoryDao;
    this.securityDao = securityDao;
    this.migrationJobDao = migrationJobDao;
    this.securityWriter = securityWriter;
    this.terraformRegistry = terraformRegistry;
    this.migrationTransaction = transactionManager == null ? null : new TransactionTemplate(transactionManager);
    this.jobTransaction = transactionManager == null ? null : new TransactionTemplate(transactionManager);
    if (jobTransaction != null) {
      jobTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
  }

  public NexusMigrationPreflight preflight(NexusMigrationRequest request)
      throws Exception {
    NexusInventory inventory = inventory(request);
    return preflight(inventory, request.targetBlobStore(), request.sourceNexusVersion());
  }

  public NexusMigrationResult migrate(NexusMigrationRequest request) throws Exception {
    NexusInventory inventory = inventory(request);
    return migrate(inventory, request);
  }

  NexusMigrationResult migrate(NexusInventory inventory, NexusMigrationRequest request) {
    var targets = prepareBlobStores(inventory, request.targetBlobStore());
    NexusMigrationPreflight preflight = describeMigration(inventory, request.sourceNexusVersion(), targets);
    NexusMigrationPlan plan = preflight.migrationPlan();
    long jobId = inJobTransaction(() -> migrationJobDao.create(
        defaultString(preflight.sourceProfile().nexusVersion(),
            defaultString(request.sourceNexusVersion(), DEFAULT_NEXUS_VERSION)),
        request.sourceBaseUrl(),
        Map.of(
            "scope", "p0-p1",
            "dryRun", request.dryRun(),
            "sourceBaseUrl", request.sourceBaseUrl(),
            "target", "current",
            "profileHash", plan.profileHash(),
            "planHash", plan.planHash(),
            "sourceAdapter", plan.adapter())));
    try {
      return inMigrationTransaction(() -> {
        ConfigMigrationCounts configCounts = migrateConfig(inventory, request.dryRun(), targets);
        NexusSecurityMigrationResult apiSecurity = migrateSecurity(inventory.securityExport(), request.dryRun());
        List<String> passwordResetRequired = passwordResetRequiredUsers(inventory.securityExport());
        NexusMigrationValidation validation =
            validateMigration(inventory, request, preflight, passwordResetRequired);
        String status = validation.failed()
            ? "finished_with_validation_failures"
            : hasRepositoryManualAction(inventory)
                ? "finished_with_manual_actions"
                : !passwordResetRequired.isEmpty()
                    ? "finished_with_password_resets_required"
                    : request.dryRun() ? "dry_run_finished" : "finished";
        NexusMigrationResult result = new NexusMigrationResult(
            jobId,
            status,
            request.dryRun(),
            preflight,
            configCounts,
            apiSecurity,
            passwordResetRequired,
            validation);
        migrationJobDao.markFinished(jobId, status, result.toSummary());
        return result;
      });
    } catch (Exception e) {
      Map<String, Object> summary = new LinkedHashMap<>();
      summary.put("jobId", jobId);
      summary.put("status", "failed");
      summary.put("error", e.getMessage());
      inJobTransaction(() -> {
        migrationJobDao.markFinished(jobId, "failed", summary);
        return null;
      });
      throw e;
    }
  }

  private <T> T inMigrationTransaction(Supplier<T> work) {
    return migrationTransaction == null ? work.get() : migrationTransaction.execute(status -> work.get());
  }

  private <T> T inJobTransaction(Supplier<T> work) {
    return jobTransaction == null ? work.get() : jobTransaction.execute(status -> work.get());
  }

  private NexusInventory inventory(NexusMigrationRequest request) throws Exception {
    try (var client = new NexusRestClient(
        request.sourceBaseUrl(),
        request.sourceUsername(),
        request.sourcePassword(),
        objectMapper)) {
      return client.readInventory();
    }
  }

  NexusMigrationPreflight preflight(
      NexusInventory inventory,
      NexusMigrationTargetBlobStore targetBlobStore) {
    return preflight(inventory, targetBlobStore, null);
  }

  NexusMigrationPreflight preflight(
      NexusInventory inventory,
      NexusMigrationTargetBlobStore targetBlobStore,
      String requestedVersion) {
    return describeMigration(inventory, requestedVersion, prepareBlobStores(inventory, targetBlobStore));
  }

  private NexusMigrationPreflight describeMigration(
      NexusInventory inventory, String requestedVersion, List<PreparedBlobStore> targets) {
    NexusSourceProfile sourceProfile = NexusSourceProfile.fromInventory(inventory, requestedVersion);
    NexusMigrationPlan migrationPlan = withRepositoryManualActions(
        new MigrationPlanBuilder().build(sourceProfile, new MigrationScope(List.of(), true, false)),
        inventory);
    List<String> warnings = new ArrayList<>(inventory.warnings());
    warnings.addAll(sourceProfile.warnings());
    List<UnsupportedRepository> unsupported = new ArrayList<>();
    List<RepositoryMigrationPlan> repositoriesToMigrate = new ArrayList<>();
    List<GroupRepositoryMigrationPlan> groupRepositories = new ArrayList<>();
    List<ProxyRemoteRisk> proxyRemoteRisks = new ArrayList<>();
    LinkedHashSet<String> migratableNames = inventory.repositories().stream()
        .filter(NexusApiMigrationService::migratableRepository)
        .map(NexusApiMigrationService::repositoryName)
        .filter(name -> name != null && !name.isBlank())
        .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
    int supported = 0;
    for (RepositoryDocument document : inventory.repositories()) {
      String name = repositoryName(document);
      String format = repositoryFormat(document);
      String type = repositoryType(document);
      if (!NexusRepositorySupport.supportedRecipe(format, type)) {
        unsupported.add(new UnsupportedRepository(name, format, type,
            NexusRepositorySupport.unsupportedReason(format, type)));
        continue;
      }
      if (unsupportedSwiftProxyRemote(document)) {
        unsupported.add(new UnsupportedRepository(
            name, format, type, "unsupported_swift_remote"));
        proxyRemoteRisks.add(new ProxyRemoteRisk(
            name, format, remoteUrl(document), "unsupported_swift_remote"));
        continue;
      }
      supported++;
      if ("apt".equalsIgnoreCase(format) && "hosted".equalsIgnoreCase(type)
          && "*".equals(string(nested(aptSettings(document), "distribution")))) {
        warnings.add("APT hosted repository " + name
            + " uses '*'. Set a named distribution before importing packages or publishing metadata.");
      }
      String credentialRisk = "proxy".equalsIgnoreCase(type) ? proxyCredentialRisk(document) : null;
      String manualActionRisk = repositoryManualActionRisk(document);
      repositoriesToMigrate.add(new RepositoryMigrationPlan(
          name,
          format,
          type,
          NexusRepositorySupport.recipe(format, type)
              .map(RepositoryRecipe::name)
              .orElse(null),
          sourceBlobStoreName(document),
          manualActionRisk == null && bool(value(document, "online"), true),
          remoteUrl(document)));
      if (repositoryTypeEnum(document) == RepositoryType.GROUP) {
        groupRepositories.add(new GroupRepositoryMigrationPlan(
            name,
            format,
            groupMembers(document).stream().filter(migratableNames::contains).toList()));
      }
      if ("proxy".equalsIgnoreCase(type)) {
        String remote = remoteUrl(document);
        proxyRemoteRisks.add(new ProxyRemoteRisk(name, format, remote,
            "swift".equalsIgnoreCase(format) && !validSwiftRemote(remote)
                ? "unsupported_swift_remote"
                : credentialRisk != null
                    ? credentialRisk
                    : remote == null ? "missing_remote_url" : "not_checked"));
      }
    }
    NexusSecurityPreflight security = securityPreflight(inventory.securityExport());
    List<String> missingPasswordUsers = passwordResetRequiredUsers(inventory.securityExport());
    if (!unsupported.isEmpty()) {
      warnings.add("Unsupported repositories will be skipped.");
    }
    if (!missingPasswordUsers.isEmpty()) {
      warnings.add("Local users without password hash compensation will need password reset.");
    }
    if (security.userTokens().found()) {
      warnings.add(security.userTokens().message() + " See security.userTokens for the affected users.");
    }
    repositoryManualActionRisks(inventory).forEach((repository, risk) -> {
      if ("unsupported_swift_remote".equals(risk)) {
        warnings.add("Swift proxy repository " + repository
            + " uses an unsupported remote and will be skipped; recreate it manually with "
            + "the GitHub base URL https://github.com/.");
      } else {
        if (containsProxyCredentialRisk(risk)) {
          warnings.add("Proxy repository " + repository
              + " requires manual upstream credential configuration (" + risk
              + "); the migrated repository will be offline.");
        }
        if (containsAptSigningRisk(risk)) {
          warnings.add("APT repository " + repository
              + " requires manual signing-key import (" + risk
              + "); the migrated repository will be offline.");
        }
        if (containsAlpineSigningRisk(risk)) {
          warnings.add("Alpine repository " + repository
              + " requires manual signing-key import (" + risk
              + "); the migrated repository will be offline.");
        }
      }
    });
    NexusRoutingRuleMigration.Plan routingPlan = routingPlan(inventory);
    warnings.addAll(routingPlan.errors());
    return new NexusMigrationPreflight(
        inventory.blobStores().size(),
        inventory.repositories().size(),
        supported,
        unsupported.size(),
        targets.stream().map(PreparedBlobStore::plan).toList(),
        repositoriesToMigrate,
        unsupported,
        groupRepositories,
        proxyRemoteRisks,
        security,
        security.users(),
        missingPasswordUsers,
        warnings,
        sourceProfile,
        migrationPlan, routingPlan);
  }

  // Only the public plan is returned to the client. The prepared row also contains credentials.
  private record PreparedBlobStore(String sourceName, String sourceType, BlobStoreRecord target) {
    BlobStoreMigrationPlan plan() {
      return new BlobStoreMigrationPlan(sourceName, sourceType, target.name(), target.type(),
          target.endpoint(), target.region(), target.bucket(), target.prefix());
    }
  }

  private List<PreparedBlobStore> prepareBlobStores(
      NexusInventory inventory, NexusMigrationTargetBlobStore targetBlobStore) {
    var template = targetBlobStore == null ? NexusMigrationTargetBlobStore.defaultS3() : targetBlobStore;
    boolean implicit = inventory.blobStores().isEmpty();
    List<Map<String, Object>> sources = implicit ? List.of(Map.of()) : inventory.blobStores();
    List<PreparedBlobStore> stores = new ArrayList<>();
    for (var source : sources) {
      String name = defaultString(string(source.get("name")), template.name());
      String type = implicit ? "implicit" : defaultString(firstString(source, "type", "blobStoreType"), "unknown");
      var proposed = blobStoreRecord(name, source, template);
      var existing = blobStoreDao.findByName(name).orElse(null);
      if (existing != null) {
        // Compare kkRepo targets, never the source Nexus backend. Keep the literal selectors
        // for the conditional SQL update, even when the template uses another spelling.
        if (!sameBackend.test(existing, proposed)) {
          throw new IllegalArgumentException("Existing target blob store '" + existing.name()
              + "' uses a different type or engine. Migration cannot change its backend.");
        }
        proposed = existing.withSettings(proposed.endpoint(), proposed.region(), proposed.bucket(),
            proposed.prefix(), proposed.attributes());
      }
      stores.add(new PreparedBlobStore(name, type, proposed));
    }
    return stores;
  }

  private NexusSecurityPreflight securityPreflight(NexusSecurityExport export) {
    NexusSecurityExport source = export == null ? NexusSecurityExport.empty() : export;
    NexusSecurityMigrationBatch batch = new NexusSecurityExportReader().read(source);
    return new NexusSecurityPreflight(
        batch.contentSelectors().size(),
        batch.privileges().size(),
        batch.roles().size(),
        batch.users().size(),
        batch.userRoleMappings().size(),
        batch.realmOrder().size(),
        (int) batch.apiKeys().stream().filter(NexusSecurityMigrationService::importableApiKey).count(),
        source.repositoryTargets().size(),
        batch.anonymousConfig() == null
            ? null
            : new SecurityAnonymousPlan(
                batch.anonymousConfig().enabled(),
                batch.anonymousConfig().userSource(),
                batch.anonymousConfig().userId(),
                batch.anonymousConfig().realmName()),
        batch.users().stream()
            .map(user -> new SecurityUserPlan(
                user.source(),
                user.id(),
                user.status(),
                user.email(),
                user.passwordHash() != null && !user.passwordHash().isBlank()))
            .toList(),
        batch.roles().stream()
            .map(role -> new SecurityRolePlan(
                role.id(),
                role.source(),
                role.name(),
                role.readOnly(),
                role.privileges(),
                role.roles()))
            .toList(),
        batch.userRoleMappings().stream()
            .map(mapping -> new SecurityUserRoleMappingPlan(
                mapping.source(),
                mapping.userId(),
                mapping.roles()))
            .toList(),
        batch.apiKeys().stream()
            .filter(NexusSecurityMigrationService::importableApiKey)
            .map(apiKey -> new SecurityApiKeyPlan(
                apiKey.domain(),
                apiKey.ownerSource(),
                apiKey.ownerUserId(),
                apiKey.displayName(),
                apiKey.status(),
                apiKey.rawApiKey() != null && !apiKey.rawApiKey().isBlank()))
            .toList(),
        batch.contentSelectors().stream()
            .map(selector -> new SecurityContentSelectorPlan(
                selector.name(),
                selector.type(),
                selector.format(),
                selector.expression()))
            .toList(),
        batch.realmOrder(),
        NexusUserTokenReport.of(source));
  }

  private static String firstString(Map<String, Object> source, String... keys) {
    for (String key : keys) {
      String value = string(source.get(key));
      if (value != null) {
        return value;
      }
    }
    return null;
  }

  private NexusRoutingRuleMigration.Plan routingPlan(NexusInventory inventory) {
    return routingRules.plan(inventory, inventory.repositories().stream()
        .filter(NexusApiMigrationService::migratableRepository).toList());
  }

  ConfigMigrationCounts migrateConfig(NexusInventory inventory, NexusMigrationRequest request) {
    return migrateConfig(inventory, request.dryRun(), prepareBlobStores(inventory, request.targetBlobStore()));
  }

  private ConfigMigrationCounts migrateConfig(
      NexusInventory inventory, boolean dryRun, List<PreparedBlobStore> targets) {
    NexusRoutingRuleMigration.Plan routingPlan = routingPlan(inventory);
    routingPlan.requireValid();
    ConfigMigrationCounts counts = configCountsOnly(inventory);
    if (dryRun) {
      return counts;
    }
    Map<String, Long> ruleIds = routingRules.apply(routingPlan);
    Map<String, String> assignments = new LinkedHashMap<>();
    routingPlan.bindings().forEach(binding -> assignments.put(binding.repository(), binding.rule()));
    Map<String, BlobStoreRecord> targetBlobStores = new LinkedHashMap<>();
    for (var store : targets) {
      targetBlobStores.put(store.sourceName(), blobStoreDao.upsertByName(store.target()));
    }
    Map<String, RepositoryRecord> migrated = new LinkedHashMap<>();
    List<RepositoryDocument> supported = inventory.repositories().stream()
        .filter(NexusApiMigrationService::migratableRepository)
        .sorted(Comparator.comparing((RepositoryDocument document) ->
            repositoryTypeEnum(document) == RepositoryType.GROUP ? 1 : 0))
        .toList();
    // Serialize target policy checks with concurrent administration on other replicas.
    Map<String, RepositoryRecord> existingTargets = new LinkedHashMap<>();
    for (String name : supported.stream().map(NexusApiMigrationService::repositoryName).sorted().toList()) {
      repositoryDao.lockByName(name).ifPresent(existing -> {
        Long incomingRule = ruleIds.get(assignments.get(name));
        if (existing.routingRuleId() != null && !existing.routingRuleId().equals(incomingRule)) {
          throw new IllegalArgumentException("Target repository routing rule changed during migration: " + name);
        }
        existingTargets.put(name, existing);
      });
    }
    for (RepositoryDocument document : supported) {
      RepositoryRecord record = repositoryRecord(document, targetBlobStores, ruleIds.get(assignments.get(repositoryName(document))));
      // A concurrent insert must fail the unique constraint, rather than overwrite its policy.
      RepositoryRecord stored = existingTargets.containsKey(record.name())
          ? repositoryDao.upsertByName(record)
          : repositoryDao.findById(repositoryDao.insert(record)).orElseThrow();
      migrated.put(record.name(), stored);
      migrateTerraformSigningKey(document, stored);
    }
    for (RepositoryDocument document : supported) {
      if (repositoryTypeEnum(document) != RepositoryType.GROUP) {
        continue;
      }
      RepositoryRecord group = migrated.get(repositoryName(document));
      if (group == null || group.id() == null) {
        continue;
      }
      List<Long> memberIds = groupMembers(document).stream()
          .map(migrated::get)
          .filter(record -> record != null && record.id() != null)
          .map(RepositoryRecord::id)
          .toList();
      repositoryDao.replaceMembers(group.id(), memberIds);
    }
    List<String> failures = routingRules.validate(routingPlan);
    if (!failures.isEmpty()) throw new IllegalStateException(String.join("; ", failures));
    return counts;
  }

  private ConfigMigrationCounts configCountsOnly(NexusInventory inventory) {
    int supported = 0;
    int unsupported = 0;
    int proxy = 0;
    int group = 0;
    for (RepositoryDocument document : inventory.repositories()) {
      if (migratableRepository(document)) {
        supported++;
        if ("proxy".equalsIgnoreCase(repositoryType(document))) {
          proxy++;
        }
        if ("group".equalsIgnoreCase(repositoryType(document))) {
          group++;
        }
      } else {
        unsupported++;
      }
    }
    return new ConfigMigrationCounts(
        inventory.blobStores().size(), supported, unsupported, proxy, group,
        inventory.routingRules().size(), routingPlan(inventory).bindings().size());
  }

  private BlobStoreRecord blobStoreRecord(
      String sourceName,
      Map<String, Object> source,
      NexusMigrationTargetBlobStore template) {
    LinkedHashMap<String, Object> attributes = new LinkedHashMap<>(
        template.attributes() == null ? Map.of() : template.attributes());
    attributes.put("source", "nexus-migration");
    attributes.put("sourceBlobStore", source);
    return new BlobStoreRecord(
        null,
        sourceName,
        defaultString(template.type(), "s3"),
        template.endpoint(),
        template.region(),
        template.bucket(),
        prefixFor(template.prefix(), sourceName, template.name()),
        Map.copyOf(attributes));
  }

  private RepositoryRecord repositoryRecord(
      RepositoryDocument document,
      Map<String, BlobStoreRecord> targetBlobStores, Long routingRuleId) {
    RepositoryRecipe recipe = NexusRepositorySupport.recipe(repositoryFormat(document), repositoryType(document))
        .orElseThrow();
    String sourceBlobStoreName = sourceBlobStoreName(document);
    BlobStoreRecord targetBlobStore = targetBlobStores.get(sourceBlobStoreName);
    if (targetBlobStore == null && !targetBlobStores.isEmpty()) {
      targetBlobStore = targetBlobStores.values().iterator().next();
    }
    LinkedHashMap<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", recipe.name());
    attributes.put("source", "nexus-migration");
    attributes.put("sourceRepository", redactSecrets(
        document.detail().isEmpty() ? document.summary() : document.detail()));
    if (recipe.type() == RepositoryType.PROXY) {
      attributes.put("proxy", proxyAttributes(document, recipe));
    }
    if (recipe.format() == RepositoryFormat.PYPI && recipe.type() == RepositoryType.PROXY) {
      attributes.put("pypi", pypiAttributes(document));
    }
    if (recipe.format() == RepositoryFormat.YUM && recipe.type() == RepositoryType.HOSTED) {
      Object yum = value(document, "yum");
      if (!(yum instanceof Map<?, ?>)) yum = nested(value(document, "attributes"), "yum");
      Object depth = nested(yum, "repodataDepth");
      attributes.put("yum", Map.of("repodataDepth", depth == null ? 0 : depth,
          "deployPolicy", RepositoryAttributes.normalizeYumDeployPolicy(nested(yum, "deployPolicy"))));
    }
    if (recipe.format().name().equals("RAW")) {
      attributes.put("raw", Map.of("contentDisposition", "ATTACHMENT"));
    }
    if (recipe.format().name().equals("DOCKER")) {
      putIfNotNull(attributes, "docker", dockerAttributes(document));
    }
    if (recipe.format() == RepositoryFormat.APT) {
      attributes.put("apt", aptAttributes(document, recipe));
    }
    if (recipe.format() == RepositoryFormat.ALPINE) {
      attributes.put("alpine", alpineAttributes(document, recipe));
    }
    boolean online = bool(value(document, "online"), true);
    if (repositoryManualActionRisk(document) != null) {
      online = false;
    }
    return new RepositoryRecord(
        null,
        repositoryName(document),
        recipe.format(),
        recipe.type(),
        recipe.name(),
        online,
        targetBlobStore == null ? null : targetBlobStore.id(),
        routingRuleId,
        proxyRemoteUrl(document, recipe),
        mavenSetting(document, "versionPolicy"),
        mavenSetting(document, "layoutPolicy"),
        normalizeWritePolicy(string(nested(value(document, "storage"), "writePolicy"))),
        bool(nested(value(document, "storage"), "strictContentTypeValidation"), true),
        Map.copyOf(attributes));
  }

  private void migrateTerraformSigningKey(RepositoryDocument document, RepositoryRecord repository) {
    if (terraformRegistry == null
        || repository.id() == null
        || repository.format() != RepositoryFormat.TERRAFORM
        || repository.type() != RepositoryType.HOSTED
        || terraformRegistry.findActiveSigningKey(repository.id()).isPresent()) {
      return;
    }
    Object raw = value(document, "terraformSigning");
    if (!(raw instanceof Map<?, ?> signing)) {
      return;
    }
    String privateArmor = string(signing.get("keypair"));
    if (privateArmor == null || privateArmor.isBlank()) {
      return;
    }
    String passphrase = defaultString(string(signing.get("passphrase")), "");
    try {
      Provider provider = NexusPgpCryptoProvider.current();
      PGPSecretKeyRingCollection rings = new PGPSecretKeyRingCollection(
          PGPUtil.getDecoderStream(new java.io.ByteArrayInputStream(
              privateArmor.getBytes(java.nio.charset.StandardCharsets.UTF_8))),
          new JcaKeyFingerprintCalculator());
      PGPSecretKeyRing selectedRing = null;
      PGPSecretKey signingKey = null;
      java.util.Iterator<PGPSecretKeyRing> ringIterator = rings.getKeyRings();
      while (ringIterator.hasNext() && signingKey == null) {
        PGPSecretKeyRing candidateRing = ringIterator.next();
        java.util.Iterator<PGPSecretKey> keys = candidateRing.getSecretKeys();
        while (keys.hasNext()) {
          PGPSecretKey candidate = keys.next();
          if (candidate.isSigningKey()) {
            JcePBESecretKeyDecryptorBuilder decryptorBuilder =
                new JcePBESecretKeyDecryptorBuilder();
            if (provider != null) decryptorBuilder.setProvider(provider);
            candidate.extractPrivateKey(decryptorBuilder.build(passphrase.toCharArray()));
            selectedRing = candidateRing;
            signingKey = candidate;
            break;
          }
        }
      }
      if (selectedRing == null || signingKey == null) {
        throw new IllegalArgumentException(
            "Nexus Terraform signing key cannot sign for repository " + repository.name());
      }
      java.io.ByteArrayOutputStream publicArmor = new java.io.ByteArrayOutputStream();
      try (ArmoredOutputStream armor = new ArmoredOutputStream(publicArmor)) {
        selectedRing.toCertificate().encode(armor);
      }
      String encrypted = new SecretCipher(EncryptionSecrets.credentialSecret()).encrypt(
          TerraformSigningKeyMaterial.encode(privateArmor, passphrase));
      terraformRegistry.insertSigningKey(new TerraformRegistryDao.SigningKey(
          repository.id(),
          1,
          OpenPgpKeyIds.format(signingKey.getKeyID()),
          encrypted,
          publicArmor.toString(java.nio.charset.StandardCharsets.UTF_8),
          java.time.Instant.now()));
    } catch (Exception e) {
      throw new IllegalArgumentException(
          "Failed importing Nexus Terraform signing key for repository " + repository.name(), e);
    }
  }

  private static Object redactSecrets(Object value) {
    if (value instanceof Map<?, ?> source) {
      LinkedHashMap<String, Object> sanitized = new LinkedHashMap<>();
      source.forEach((key, child) -> {
        String name = String.valueOf(key);
        String lower = name.toLowerCase(Locale.ROOT);
        boolean sensitive = lower.contains("password")
            || lower.contains("passphrase")
            || lower.contains("secret")
            || lower.contains("credential")
            || lower.contains("bearer")
            || lower.contains("token")
            || lower.contains("keypair")
            || lower.contains("privatekey");
        sanitized.put(name, sensitive ? "<redacted>" : redactSecrets(child));
      });
      return java.util.Collections.unmodifiableMap(sanitized);
    }
    if (value instanceof List<?> values) {
      return values.stream().map(NexusApiMigrationService::redactSecrets).toList();
    }
    return value;
  }

  private NexusSecurityMigrationResult migrateSecurity(
      NexusSecurityExport export,
      boolean dryRun) {
    if (export == null) {
      return NexusSecurityMigrationResult.empty();
    }
    NexusSecurityMigrationWriter writer = dryRun ? new NoopSecurityMigrationWriter() : securityWriter;
    return new NexusSecurityMigrationService(new NexusSecurityRecordMapper(), writer)
        .migrate(new NexusSecurityExportReader().read(export));
  }

  private NexusMigrationValidation validateMigration(
      NexusInventory inventory,
      NexusMigrationRequest request,
      NexusMigrationPreflight preflight,
      List<String> passwordResetRequired) {
    List<ValidationCheck> checks = new ArrayList<>();
    if (request.dryRun()) {
      checks.add(new ValidationCheck(
          "runtime",
          "target writes",
          ValidationStatus.SKIPPED.name(),
          "Dry-run only; target database validation was skipped.",
          List.of()));
    } else {
      checks.add(validateBlobStores(inventory, request.targetBlobStore()));
      var expected = expectedRepositoryNames(inventory);
      var names = new LinkedHashSet<>(expected);
      var groups = inventory.repositories().stream()
          .filter(document -> NexusRepositorySupport.supportedRecipe(repositoryFormat(document), repositoryType(document))
              && repositoryTypeEnum(document) == RepositoryType.GROUP)
          .toList();
      for (var group : groups) {
        names.add(repositoryName(group));
        names.addAll(groupMembers(group));
      }
      var targets = names.isEmpty() ? Map.<String, RepositoryRecord>of() : repositoryDao.findByNames(List.copyOf(names));
      checks.add(validateRepositories(expected, targets));
      checks.add(validateGroupMembers(groups, targets));
      List<String> routingFailures = routingRules.validate(preflight.routingRules());
      checks.add(new ValidationCheck("routing-rules", "rules and repository bindings",
          routingFailures.isEmpty() ? "PASS" : "FAIL",
          "Source policy checksum: " + preflight.routingRules().checksum(), routingFailures));
      checks.add(validateSecurityObjects(inventory.securityExport()));
      checks.add(validateLocalUserPasswordHashes(passwordResetRequired));
    }
    if (preflight.unsupportedRepositories() > 0) {
      checks.add(new ValidationCheck(
          "repository",
          "unsupported repositories",
          ValidationStatus.MANUAL.name(),
          "Unsupported repositories were intentionally skipped.",
          preflight.unsupported().stream()
              .map(repo -> repo.name() + " (" + repo.format() + "/" + repo.type() + "): " + repo.reason())
              .toList()));
    } else {
      checks.add(new ValidationCheck(
          "repository",
          "unsupported repositories",
          ValidationStatus.PASS.name(),
          "No unsupported repositories were reported by source inventory.",
          List.of()));
    }
    checks.add(validateProxyCredentials(inventory));
    checks.add(validateAptSigningKeys(inventory));
    checks.add(validateAlpineSigningKeys(inventory));
    checks.add(validateApiKeyExport(inventory));
    NexusUserTokenReport userTokens = preflight.security().userTokens();
    if (userTokens.found()) {
      // Not even a stored copy from an older importer counts: it does not make the Basic credential work.
      checks.add(new ValidationCheck(
          "security",
          "user tokens",
          ValidationStatus.FAIL.name(),
          userTokens.message(),
          userTokens.details()));
    }
    checks.add(validatePlanHashes(preflight));
    return new NexusMigrationValidation(checks.stream()
        .anyMatch(check -> ValidationStatus.FAIL.name().equals(check.status())),
        checks.stream()
            .filter(check -> ValidationStatus.MANUAL.name().equals(check.status()))
            .map(check -> check.scope() + "/" + check.name())
            .toList(),
        checks);
  }

  private ValidationCheck validateBlobStores(
      NexusInventory inventory,
      NexusMigrationTargetBlobStore targetBlobStore) {
    List<String> expectedNames = inventory.blobStores().stream()
        .map(source -> defaultString(string(source.get("name")),
            targetBlobStore == null ? "default" : targetBlobStore.name()))
        .distinct()
        .toList();
    List<String> names = expectedNames.isEmpty()
        ? List.of(targetBlobStore == null ? "default" : defaultString(targetBlobStore.name(), "default"))
        : expectedNames;
    List<String> missing = names.stream()
        .filter(name -> blobStoreDao.findByName(name).isEmpty())
        .toList();
    return missing.isEmpty()
        ? new ValidationCheck(
            "blob-store",
            "configuration",
            ValidationStatus.PASS.name(),
            "All source blob store names are present in target.",
            names)
        : new ValidationCheck(
            "blob-store",
            "configuration",
            ValidationStatus.FAIL.name(),
            "Some source blob store names are missing in target.",
            missing);
  }

  private ValidationCheck validateRepositories(List<String> expectedNames, Map<String, RepositoryRecord> targets) {
    List<String> missing = expectedNames.stream()
        .filter(name -> !targets.containsKey(name))
        .toList();
    return missing.isEmpty()
        ? new ValidationCheck(
            "repository",
            "configuration",
            ValidationStatus.PASS.name(),
            "All supported source repositories are present in target.",
            expectedNames)
        : new ValidationCheck(
            "repository",
            "configuration",
            ValidationStatus.FAIL.name(),
            "Some supported source repositories are missing in target.",
            missing);
  }

  private ValidationCheck validateGroupMembers(List<RepositoryDocument> groups, Map<String, RepositoryRecord> targets) {
    List<String> mismatches = new ArrayList<>();
    var members = groups.isEmpty() ? Map.<Long, List<String>>of() : repositoryDao.listAllGroupMembers();
    for (RepositoryDocument document : groups) {
      String groupName = repositoryName(document);
      RepositoryRecord group = targets.get(groupName);
      if (group == null || group.id() == null) {
        mismatches.add(groupName + ": group repository is missing");
        continue;
      }
      List<String> expected = groupMembers(document).stream().filter(targets::containsKey).toList();
      List<String> actual = members.getOrDefault(group.id(), List.of());
      if (!expected.equals(actual)) {
        mismatches.add(groupName + ": expected " + expected + " but found " + actual);
      }
    }
    return mismatches.isEmpty()
        ? new ValidationCheck(
            "repository",
            "group members",
            ValidationStatus.PASS.name(),
            "All supported group member orders match the source inventory.",
            List.of())
        : new ValidationCheck(
            "repository",
            "group members",
            ValidationStatus.FAIL.name(),
            "Some group repository member orders do not match source inventory.",
            mismatches);
  }

  private ValidationCheck validateSecurityObjects(NexusSecurityExport export) {
    NexusSecurityMigrationBatch batch = new NexusSecurityExportReader().read(export);
    List<ObjectKey> keys = new ArrayList<>();
    batch.users().forEach(user -> keys.add(new ObjectKey(ObjectType.USER, user.id(), user.source(), null)));
    batch.roles().forEach(role -> keys.add(new ObjectKey(ObjectType.ROLE, role.id(), null, null)));
    batch.privileges().forEach(privilege -> keys.add(new ObjectKey(ObjectType.PRIVILEGE, privilege.id(), null, null)));
    // Include deliberately skipped keys such as Nexus Pro user tokens in the missing report.
    batch.apiKeys().forEach(key -> keys.add(new ObjectKey(
        ObjectType.API_KEY, key.ownerUserId(), key.ownerSource(), key.domain())));
    List<String> missing = keys.isEmpty() ? List.of() : securityDao.missingObjects(keys).stream().map(key -> switch (key.type()) {
      case USER -> "user:" + key.source() + "/" + key.id();
      case ROLE -> "role:" + key.id();
      case PRIVILEGE -> "privilege:" + key.id();
      case API_KEY -> "api-key:" + key.domain() + "/" + key.source() + "/" + key.id();
    }).toList();
    return missing.isEmpty()
        ? new ValidationCheck(
            "security",
            "objects",
            ValidationStatus.PASS.name(),
            "All source users, roles, privileges, and API keys are present in target.",
            List.of(
                "users=" + batch.users().size(),
                "roles=" + batch.roles().size(),
                "privileges=" + batch.privileges().size(),
                "apiKeys=" + batch.apiKeys().size()))
        : new ValidationCheck(
            "security",
            "objects",
            ValidationStatus.FAIL.name(),
            "Some source security objects are missing in target.",
            missing);
  }

  private ValidationCheck validateApiKeyExport(NexusInventory inventory) {
    int apiKeys = inventory.securityExport().apiKeys().size();
    boolean warning = inventory.warnings().stream()
        .anyMatch(value -> value.contains("security internals") || value.contains("API keys"));
    if (apiKeys > 0) {
      return new ValidationCheck(
          "security",
          "api keys",
          ValidationStatus.PASS.name(),
          "Source API keys were exported and included in the security migration.",
          List.of("apiKeys=" + apiKeys));
    }
    if (warning) {
      return new ValidationCheck(
          "security",
          "api keys",
          ValidationStatus.MANUAL.name(),
          "Source Nexus did not expose raw API key material; reset or reissue tokens after migration if required.",
          inventory.warnings().stream()
              .filter(value -> value.contains("security internals") || value.contains("API keys"))
              .toList());
    }
    return new ValidationCheck(
        "security",
        "api keys",
        ValidationStatus.PASS.name(),
            "No source API keys were exported.",
            List.of("apiKeys=0"));
  }

  private ValidationCheck validateProxyCredentials(NexusInventory inventory) {
    Map<String, String> risks = proxyCredentialRisks(inventory);
    if (risks.isEmpty()) {
      return new ValidationCheck(
          "repository",
          "proxy credentials",
          ValidationStatus.PASS.name(),
          "No configured proxy credential was omitted or masked by the source Nexus REST API.",
          List.of());
    }
    return new ValidationCheck(
        "repository",
        "proxy credentials",
        ValidationStatus.MANUAL.name(),
        "Some source proxy credentials cannot be recovered; affected target repositories are offline "
            + "until credentials are configured manually.",
        risks.entrySet().stream()
            .map(entry -> entry.getKey() + ": " + entry.getValue())
            .toList());
  }

  private ValidationCheck validateAptSigningKeys(NexusInventory inventory) {
    Map<String, String> risks = repositoryManualActionRisks(inventory).entrySet().stream()
        .filter(entry -> containsAptSigningRisk(entry.getValue()))
        .collect(java.util.stream.Collectors.toMap(
            Map.Entry::getKey,
            Map.Entry::getValue,
            (left, right) -> left,
            LinkedHashMap::new));
    if (risks.isEmpty()) {
      return new ValidationCheck(
          "repository",
          "APT signing keys",
          ValidationStatus.PASS.name(),
          "No migrated APT repository requires a local signing key.",
          List.of());
    }
    return new ValidationCheck(
        "repository",
        "APT signing keys",
        ValidationStatus.MANUAL.name(),
        "APT private signing keys require explicit administrator import; affected target "
            + "repositories remain offline until their existing key is configured.",
        risks.entrySet().stream()
            .map(entry -> entry.getKey() + ": " + entry.getValue())
            .toList());
  }

  private ValidationCheck validateAlpineSigningKeys(NexusInventory inventory) {
    Map<String, String> risks = repositoryManualActionRisks(inventory).entrySet().stream()
        .filter(entry -> containsAlpineSigningRisk(entry.getValue()))
        .collect(java.util.stream.Collectors.toMap(
            Map.Entry::getKey,
            Map.Entry::getValue,
            (left, right) -> left,
            LinkedHashMap::new));
    if (risks.isEmpty()) {
      return new ValidationCheck(
          "repository",
          "Alpine signing keys",
          ValidationStatus.PASS.name(),
          "No migrated Alpine repository requires a local signing key.",
          List.of());
    }
    return new ValidationCheck(
        "repository",
        "Alpine signing keys",
        ValidationStatus.MANUAL.name(),
        "Alpine private signing keys require explicit administrator import; affected target "
            + "repositories remain offline until their existing RSA key is configured.",
        risks.entrySet().stream()
            .map(entry -> entry.getKey() + ": " + entry.getValue())
            .toList());
  }

  private ValidationCheck validatePlanHashes(NexusMigrationPreflight preflight) {
    NexusMigrationPlan plan = preflight.migrationPlan();
    String profileHash = plan == null ? null : plan.profileHash();
    String planHash = plan == null ? null : plan.planHash();
    boolean present = profileHash != null && !profileHash.isBlank()
        && planHash != null && !planHash.isBlank();
    return present
        ? new ValidationCheck(
            "migration",
            "profile and plan hashes",
            ValidationStatus.PASS.name(),
            "Profile and plan hashes were recorded for deterministic resume validation.",
            List.of("profileHash=" + profileHash, "planHash=" + planHash))
        : new ValidationCheck(
            "migration",
            "profile and plan hashes",
            ValidationStatus.FAIL.name(),
            "Profile and plan hashes were not generated.",
            List.of());
  }

  private ValidationCheck validateLocalUserPasswordHashes(List<String> passwordResetRequired) {
    return passwordResetRequired.isEmpty()
        ? new ValidationCheck(
            "security",
            "local user password hashes",
            ValidationStatus.PASS.name(),
            "All migrated local users have password hashes, so original Nexus passwords can be verified by kkrepo.",
            List.of())
        : new ValidationCheck(
            "security",
            "local user password hashes",
            ValidationStatus.MANUAL.name(),
            "Some local users require password reset because source Nexus did not expose password hashes.",
            passwordResetRequired);
  }

  private List<String> expectedRepositoryNames(NexusInventory inventory) {
    LinkedHashSet<String> names = new LinkedHashSet<>();
    inventory.repositories().stream()
        .filter(NexusApiMigrationService::migratableRepository)
        .map(NexusApiMigrationService::repositoryName)
        .forEach(names::add);
    return List.copyOf(names);
  }

  private List<String> passwordResetRequiredUsers(NexusSecurityExport apiSecurityExport) {
    return new NexusSecurityExportReader().read(apiSecurityExport).users().stream()
        .filter(user -> localUser(user.source()))
        .filter(user -> !"anonymous".equals(user.id()))
        .filter(user -> user.passwordHash() == null || user.passwordHash().isBlank())
        .map(user -> user.source() + "/" + user.id())
        .sorted()
        .toList();
  }

  private boolean localUser(String source) {
    return "Local".equalsIgnoreCase(source) || "default".equalsIgnoreCase(source);
  }

  private static String repositoryName(RepositoryDocument document) {
    return string(value(document, "name"));
  }

  private static String repositoryFormat(RepositoryDocument document) {
    return string(value(document, "format"));
  }

  private static String repositoryType(RepositoryDocument document) {
    return string(value(document, "type"));
  }

  private static RepositoryType repositoryTypeEnum(RepositoryDocument document) {
    return NexusRepositorySupport.type(repositoryType(document));
  }

  private static Object value(RepositoryDocument document, String key) {
    Object detailValue = document.detail().get(key);
    return detailValue == null ? document.summary().get(key) : detailValue;
  }

  private static String sourceBlobStoreName(RepositoryDocument document) {
    return defaultString(string(nested(value(document, "storage"), "blobStoreName")), "default");
  }

  private static String remoteUrl(RepositoryDocument document) {
    Object proxy = value(document, "proxy");
    String remote = string(nested(proxy, "remoteUrl"));
    if (remote != null) {
      return remote;
    }
    Object attributes = value(document, "attributes");
    return string(nested(nested(attributes, "proxy"), "remoteUrl"));
  }

  private static String proxyRemoteUrl(RepositoryDocument document, RepositoryRecipe recipe) {
    String remote = remoteUrl(document);
    if (recipe != null && recipe.format() == RepositoryFormat.SWIFT
        && recipe.type() == RepositoryType.PROXY) {
      if (!validSwiftRemote(remote)) {
        throw new IllegalArgumentException(
            "Nexus Swift proxy remote must be the GitHub base URL https://github.com/");
      }
      return "https://github.com/";
    }
    if ((remote == null || remote.isBlank())
        && recipe != null
        && recipe.format().name().equals("PUB")
        && recipe.type() == RepositoryType.PROXY) {
      return "https://pub.dev/";
    }
    return remote;
  }

  private static boolean validSwiftRemote(String remote) {
    String candidate = remote == null || remote.isBlank() ? "https://github.com/" : remote.trim();
    try {
      URI uri = new URI(candidate);
      String path = uri.getPath();
      return "https".equalsIgnoreCase(uri.getScheme())
          && "github.com".equalsIgnoreCase(uri.getHost())
          && (uri.getPort() == -1 || uri.getPort() == 443)
          && uri.getUserInfo() == null
          && uri.getQuery() == null
          && uri.getFragment() == null
          && (path == null || path.isBlank() || "/".equals(path));
    } catch (URISyntaxException e) {
      return false;
    }
  }

  private static boolean unsupportedSwiftProxyRemote(RepositoryDocument document) {
    return "swift".equalsIgnoreCase(repositoryFormat(document))
        && repositoryTypeEnum(document) == RepositoryType.PROXY
        && !validSwiftRemote(remoteUrl(document));
  }

  private static boolean migratableRepository(RepositoryDocument document) {
    return NexusRepositorySupport.supportedRecipe(
        repositoryFormat(document), repositoryType(document))
        && !unsupportedSwiftProxyRemote(document);
  }

  private static Map<String, Object> proxyAttributes(RepositoryDocument document, RepositoryRecipe recipe) {
    LinkedHashMap<String, Object> attributes = new LinkedHashMap<>();
    putIfNotNull(attributes, "remoteUrl", proxyRemoteUrl(document, recipe));
    putIfNotNull(attributes, "contentMaxAgeMinutes", intValue(nested(value(document, "proxy"), "contentMaxAge")));
    putIfNotNull(attributes, "metadataMaxAgeMinutes", intValue(nested(value(document, "proxy"), "metadataMaxAge")));
    Object httpClient = value(document, "httpClient");
    putIfNotNull(attributes, "autoBlock", boolOrNull(nested(httpClient, "autoBlock")));
    putIfNotNull(attributes, "blockOutboundConnections", boolOrNull(nested(httpClient, "blocked")));
    putProxyAuthentication(attributes, nested(httpClient, "authentication"));
    Object authentication = nested(httpClient, "authentication");
    if ("nuget".equalsIgnoreCase(repositoryFormat(document))
        && "ntlm".equalsIgnoreCase(string(nested(authentication, "type")))) {
      attributes.put("remoteAuthenticationType", "ntlm");
      putIfNotNull(attributes, "remoteNtlmDomain", firstNonBlank(
          string(nested(authentication, "ntlmDomain")), string(nested(authentication, "domain"))));
      putIfNotNull(attributes, "remoteNtlmHost", firstNonBlank(
          string(nested(authentication, "ntlmHost")), string(nested(authentication, "host"))));
    }
    putIfNotNull(attributes, "negativeCache", value(document, "negativeCache"));
    // The source snapshot already keeps a recursively redacted copy. Do not persist the raw
    // nested httpClient here; runtime credentials live only in the DAO-encrypted fields above.
    return Map.copyOf(attributes);
  }

  private static Map<String, Object> pypiAttributes(RepositoryDocument document) {
    Object raw = value(document, "pypi");
    if (!(raw instanceof Map<?, ?>)) {
      raw = nested(value(document, "attributes"), "pypi");
    }
    Object configured = nested(raw, "indexPath");
    // Do not use string(...): an explicit empty value selects the upstream root index.
    String indexPath = configured == null ? "/simple" : String.valueOf(configured).trim();
    return Map.of("indexPath", indexPath);
  }

  private static Object aptSettings(RepositoryDocument document) {
    Object raw = value(document, "apt");
    return raw instanceof Map<?, ?> ? raw : nested(value(document, "attributes"), "apt");
  }

  private static Map<String, Object> aptAttributes(
      RepositoryDocument document, RepositoryRecipe recipe) {
    Object raw = aptSettings(document);
    String distribution = string(nested(raw, "distribution"));
    boolean flat = bool(nested(raw, "flat"), false);
    boolean hosted = recipe.type() == RepositoryType.HOSTED;
    LinkedHashMap<String, Object> attributes = new LinkedHashMap<>();
    if (distribution != null) {
      attributes.put("distribution", distribution);
    } else if (hosted) {
      attributes.put("distribution", "stable");
    }
    attributes.put("component", "main");
    attributes.put("architectures", List.of(
        "amd64", "arm64", "armhf", "i386", "ppc64el", "s390x"));
    attributes.put("flat", !hosted && flat);
    attributes.put(
        "enforceDistribution",
        hosted || bool(nested(raw, "enforceDistribution"),
            distribution != null && !"*".equals(distribution)));
    attributes.put("metadataMode", hosted || aptSigningConfigured(document)
        ? "RESIGN" : "PASSTHROUGH");
    if (hosted) {
      attributes.put("validUntilDays", 30);
    }
    attributes.put("origin", "kkRepo");
    attributes.put("label", "kkRepo");
    return Map.copyOf(attributes);
  }

  private static Object aptSigning(RepositoryDocument document) {
    Object signing = value(document, "aptSigning");
    if (!(signing instanceof Map<?, ?>)) {
      signing = nested(value(document, "attributes"), "aptSigning");
    }
    return signing;
  }

  private static boolean aptSigningConfigured(RepositoryDocument document) {
    return aptSigning(document) instanceof Map<?, ?> values && !values.isEmpty();
  }

  private static Map<String, Object> alpineAttributes(
      RepositoryDocument document, RepositoryRecipe recipe) {
    Object raw = value(document, "alpine");
    if (!(raw instanceof Map<?, ?>)) {
      raw = nested(value(document, "attributes"), "alpine");
    }
    Object signing = alpineSigning(document);
    boolean localSigning = recipe.type() != RepositoryType.PROXY
        || alpineSigningConfigured(document);
    LinkedHashMap<String, Object> attributes = new LinkedHashMap<>();
    putStringListIfPresent(attributes, "distributions", nested(raw, "distributions"));
    putStringListIfPresent(attributes, "channels", nested(raw, "channels"));
    putStringListIfPresent(attributes, "architectures", nested(raw, "architectures"));
    attributes.put("metadataMode", localSigning ? "RESIGN" : "PASSTHROUGH");
    attributes.put("verifyUpstreamSignatures",
        recipe.type() != RepositoryType.PROXY || localSigning);
    attributes.put("staleIfError", bool(nested(raw, "staleIfError"), true));
    String keyFilename = firstNonBlank(
        string(nested(signing, "keyFilename")),
        string(nested(signing, "keyName")),
        repositoryName(document) + ".rsa.pub");
    attributes.put("keyFilename", keyFilename);
    attributes.put("signatureType", "RSA");
    attributes.put("description", firstNonBlank(
        string(nested(raw, "description")), "Migrated from Nexus Alpine repository"));
    attributes.put("upstreamPublicKeys", List.of());
    return Map.copyOf(attributes);
  }

  private static Object alpineSigning(RepositoryDocument document) {
    Object signing = value(document, "alpineSigning");
    if (!(signing instanceof Map<?, ?>)) {
      signing = nested(value(document, "attributes"), "alpineSigning");
    }
    if (!(signing instanceof Map<?, ?>)) {
      signing = nested(value(document, "alpine"), "signing");
    }
    return signing;
  }

  private static boolean alpineSigningConfigured(RepositoryDocument document) {
    return alpineSigning(document) instanceof Map<?, ?> values && !values.isEmpty();
  }

  private static NexusMigrationPlan withRepositoryManualActions(
      NexusMigrationPlan plan,
      NexusInventory inventory) {
    Map<String, String> risks = repositoryManualActionRisks(inventory);
    if (risks.isEmpty()) {
      return plan;
    }
    List<NexusMigrationPlanItem> items = plan.items().stream()
        .map(item -> {
          String risk = "repository".equals(item.area()) ? risks.get(item.name()) : null;
          if (risk == null) {
            return item;
          }
          ArrayList<String> reasons = new ArrayList<>(item.reasons());
          ArrayList<String> warnings = new ArrayList<>(item.warnings());
          if ("unsupported_swift_remote".equals(risk)) {
            reasons.add("Source Nexus uses a Swift proxy remote that kkrepo cannot reproduce; "
                + "recreate the repository manually with https://github.com/.");
            warnings.add("Target repository will be skipped because Swift proxy mode only supports "
                + "the GitHub base URL.");
          } else {
            if (containsProxyCredentialRisk(risk)) {
              reasons.add("Source Nexus omitted or masked the configured upstream credential; "
                  + "configure it manually before enabling the migrated proxy repository.");
              warnings.add("Target repository will be migrated offline because the upstream credential "
                  + "cannot be recovered from the Nexus REST response (" + risk + ").");
            }
            if (containsAptSigningRisk(risk)) {
              reasons.add("APT signing keys are not imported without explicit administrator approval; "
                  + "import the existing private key before enabling the migrated repository.");
              warnings.add("Target APT repository will be migrated offline so it cannot silently create "
                  + "a replacement signing identity (" + risk + ").");
            }
            if (containsAlpineSigningRisk(risk)) {
              reasons.add("Alpine signing keys are not imported without explicit administrator approval; "
                  + "import the existing PKCS#8 RSA private key before enabling the migrated repository.");
              warnings.add("Target Alpine repository will be migrated offline so it cannot silently create "
                  + "a replacement signing identity (" + risk + ").");
            }
          }
          return new NexusMigrationPlanItem(
              item.area(),
              item.name(),
              item.format(),
              item.type(),
              SupportStatus.NEEDS_MANUAL_ACTION,
              item.sourceAdapter(),
              item.formatAdapter(),
              item.readMode(),
              item.writeMode(),
              item.checksumMode(),
              item.resumeKey(),
              reasons,
              warnings);
        })
        .toList();
    LinkedHashSet<String> warnings = new LinkedHashSet<>(plan.warnings());
    if (risks.containsValue("unsupported_swift_remote")) {
      warnings.add("Swift proxies with non-GitHub remotes are skipped and require manual recreation.");
    }
    if (risks.values().stream().anyMatch(NexusApiMigrationService::containsProxyCredentialRisk)) {
      warnings.add("Some proxy credentials were omitted or masked by the source Nexus REST API; "
          + "the affected target repositories are offline until credentials are configured manually.");
    }
    if (risks.values().stream().anyMatch(NexusApiMigrationService::containsAptSigningRisk)) {
      warnings.add("APT repositories that require a local signing identity are migrated offline until "
          + "an administrator explicitly imports the existing private key.");
    }
    if (risks.values().stream().anyMatch(NexusApiMigrationService::containsAlpineSigningRisk)) {
      warnings.add("Alpine repositories that require a local signing identity are migrated offline until "
          + "an administrator explicitly imports the existing PKCS#8 RSA private key.");
    }
    LinkedHashSet<String> manualActions = new LinkedHashSet<>(plan.manualActions());
    risks.keySet().forEach(repository -> manualActions.add("repository:" + repository));
    List<String> warningList = List.copyOf(warnings);
    List<String> manualActionList = List.copyOf(manualActions);
    return new NexusMigrationPlan(
        plan.adapter(),
        plan.profileHash(),
        MigrationPlanHashes.planHash(plan.adapter(), items, warningList, manualActionList),
        items,
        warningList,
        manualActionList);
  }

  private static boolean hasRepositoryManualAction(NexusInventory inventory) {
    return !repositoryManualActionRisks(inventory).isEmpty();
  }

  private static Map<String, String> repositoryManualActionRisks(NexusInventory inventory) {
    LinkedHashMap<String, String> risks = new LinkedHashMap<>(proxyCredentialRisks(inventory));
    inventory.repositories().stream()
        .filter(NexusApiMigrationService::unsupportedSwiftProxyRemote)
        .sorted(Comparator.comparing(
            NexusApiMigrationService::repositoryName,
            Comparator.nullsLast(String::compareTo)))
        .forEach(document -> addRisk(
            risks, repositoryName(document), "unsupported_swift_remote"));
    inventory.repositories().stream()
        .sorted(Comparator.comparing(
            NexusApiMigrationService::repositoryName,
            Comparator.nullsLast(String::compareTo)))
        .forEach(document -> addRisk(
            risks, repositoryName(document), aptSigningRisk(document)));
    inventory.repositories().stream()
        .sorted(Comparator.comparing(
            NexusApiMigrationService::repositoryName,
            Comparator.nullsLast(String::compareTo)))
        .forEach(document -> addRisk(
            risks, repositoryName(document), alpineSigningRisk(document)));
    return java.util.Collections.unmodifiableMap(risks);
  }

  private static String repositoryManualActionRisk(RepositoryDocument document) {
    String risk = repositoryTypeEnum(document) == RepositoryType.PROXY
        ? proxyCredentialRisk(document) : null;
    return combineRisk(combineRisk(risk, aptSigningRisk(document)), alpineSigningRisk(document));
  }

  private static String aptSigningRisk(RepositoryDocument document) {
    if (!"apt".equalsIgnoreCase(repositoryFormat(document))) {
      return null;
    }
    RepositoryType type = repositoryTypeEnum(document);
    if (type != RepositoryType.HOSTED
        && !(type == RepositoryType.PROXY && aptSigningConfigured(document))) {
      return null;
    }
    Object signing = aptSigning(document);
    String keypair = string(nested(signing, "keypair"));
    if (keypair == null || keypair.isBlank()) {
      return "missing_apt_signing_key";
    }
    if (maskedSecret(keypair)) {
      return "masked_apt_signing_key";
    }
    if (!keypair.contains("BEGIN PGP PRIVATE KEY BLOCK")) {
      return "invalid_apt_signing_key";
    }
    String passphrase = string(nested(signing, "passphrase"));
    if (maskedSecret(passphrase)) {
      return "masked_apt_signing_passphrase";
    }
    return "apt_signing_key_import_required";
  }

  private static String alpineSigningRisk(RepositoryDocument document) {
    if (!"alpine".equalsIgnoreCase(repositoryFormat(document))) {
      return null;
    }
    RepositoryType type = repositoryTypeEnum(document);
    if (type == RepositoryType.PROXY && !alpineSigningConfigured(document)) {
      return null;
    }
    if (type != RepositoryType.HOSTED
        && type != RepositoryType.GROUP
        && type != RepositoryType.PROXY) {
      return null;
    }
    Object signing = alpineSigning(document);
    String keypair = firstNonBlank(
        string(nested(signing, "keypair")),
        string(nested(signing, "privateKey")));
    if (keypair == null || keypair.isBlank()) {
      return "missing_alpine_signing_key";
    }
    if (maskedSecret(keypair)) {
      return "masked_alpine_signing_key";
    }
    if (!keypair.contains("BEGIN PRIVATE KEY")) {
      return "invalid_alpine_signing_key";
    }
    String passphrase = string(nested(signing, "passphrase"));
    if (maskedSecret(passphrase)) {
      return "masked_alpine_signing_passphrase";
    }
    return "alpine_signing_key_import_required";
  }

  private static boolean containsProxyCredentialRisk(String risk) {
    return risk != null && risk.contains("proxy_credential");
  }

  private static boolean containsAptSigningRisk(String risk) {
    return risk != null && risk.contains("apt_signing");
  }

  private static boolean containsAlpineSigningRisk(String risk) {
    return risk != null && risk.contains("alpine_signing");
  }

  private static void addRisk(Map<String, String> risks, String repository, String risk) {
    if (repository == null || risk == null) {
      return;
    }
    risks.merge(repository, risk, NexusApiMigrationService::combineRisk);
  }

  private static String combineRisk(String left, String right) {
    if (left == null || left.isBlank()) return right;
    if (right == null || right.isBlank() || left.contains(right)) return left;
    return left + "," + right;
  }

  private static Map<String, String> proxyCredentialRisks(NexusInventory inventory) {
    LinkedHashMap<String, String> risks = new LinkedHashMap<>();
    for (RepositoryDocument document : inventory.repositories().stream()
        .sorted(Comparator.comparing(
            NexusApiMigrationService::repositoryName,
            Comparator.nullsLast(String::compareTo)))
        .toList()) {
      if (repositoryTypeEnum(document) != RepositoryType.PROXY
          || !NexusRepositorySupport.supportedRecipe(
              repositoryFormat(document), repositoryType(document))) {
        continue;
      }
      String risk = proxyCredentialRisk(document);
      if (risk != null) {
        risks.put(repositoryName(document), risk);
      }
    }
    return java.util.Collections.unmodifiableMap(risks);
  }

  private static String proxyCredentialRisk(RepositoryDocument document) {
    Object authentication = nested(value(document, "httpClient"), "authentication");
    if (!(authentication instanceof Map<?, ?> values) || values.isEmpty()) {
      return null;
    }
    String type = string(nested(authentication, "type"));
    String username = string(nested(authentication, "username"));
    String password = string(nested(authentication, "password"));
    String bearerToken = firstNonBlank(
        string(nested(authentication, "bearerToken")),
        string(nested(authentication, "token")));
    String value = string(nested(authentication, "value"));
    boolean noAuthentication = type != null
        && ("none".equalsIgnoreCase(type) || "anonymous".equalsIgnoreCase(type))
        && username == null
        && password == null
        && bearerToken == null
        && value == null;
    if (noAuthentication) {
      return null;
    }
    boolean configured = type != null
        || username != null
        || password != null
        || bearerToken != null
        || value != null;
    if (!configured) {
      return null;
    }
    boolean bearer = bearerAuthentication(type) || bearerToken != null;
    String secret = bearer
        ? firstNonBlank(bearerToken, password, value)
        : firstNonBlank(password, value);
    if (secret == null) {
      return "missing_proxy_credential_secret";
    }
    if (maskedSecret(secret)) {
      return "masked_proxy_credential_secret";
    }
    if (!bearer && username == null) {
      return "missing_proxy_credential_username";
    }
    return null;
  }

  private static boolean maskedSecret(String value) {
    if (value == null) {
      return false;
    }
    String normalized = value.trim().toLowerCase(Locale.ROOT);
    return normalized.matches("[\\*\\u2022]+")
        || "redacted".equals(normalized)
        || "<redacted>".equals(normalized)
        || "[redacted]".equals(normalized);
  }

  private static void putProxyAuthentication(
      Map<String, Object> attributes,
      Object authentication) {
    String type = string(nested(authentication, "type"));
    String bearerToken = firstNonBlank(
        string(nested(authentication, "bearerToken")),
        string(nested(authentication, "token")));
    String password = string(nested(authentication, "password"));
    if (bearerToken == null && bearerAuthentication(type)) {
      bearerToken = firstNonBlank(password, string(nested(authentication, "value")));
    }
    if (maskedSecret(bearerToken)) {
      bearerToken = null;
    }
    if (bearerToken != null) {
      attributes.put("remoteBearerToken", bearerToken);
      return;
    }

    String username = string(nested(authentication, "username"));
    String basicPassword = firstNonBlank(password, string(nested(authentication, "value")));
    putIfNotNull(attributes, "remoteUsername", username);
    if (username != null && !maskedSecret(basicPassword)) {
      putIfNotNull(attributes, "remotePassword", basicPassword);
    }
  }

  private static boolean bearerAuthentication(String type) {
    if (type == null) {
      return false;
    }
    String normalized = type.trim().toLowerCase(Locale.ROOT);
    return normalized.contains("bearer") || normalized.equals("token");
  }

  private static List<String> groupMembers(RepositoryDocument document) {
    Object group = value(document, "group");
    Object memberNames = nested(group, "memberNames");
    if (!(memberNames instanceof Iterable<?> iterable)) {
      return List.of();
    }
    ArrayList<String> values = new ArrayList<>();
    for (Object item : iterable) {
      String value = string(item);
      if (value != null) {
        values.add(value);
      }
    }
    return List.copyOf(values);
  }

  private static void putStringListIfPresent(
      Map<String, Object> target, String key, Object raw) {
    if (!(raw instanceof Iterable<?> iterable)) return;
    ArrayList<String> values = new ArrayList<>();
    for (Object item : iterable) {
      String value = string(item);
      if (value != null && !values.contains(value)) values.add(value);
    }
    if (!values.isEmpty()) target.put(key, List.copyOf(values));
  }

  private static String mavenSetting(RepositoryDocument document, String key) {
    return upper(string(nested(value(document, "maven"), key)));
  }

  private static Map<String, Object> dockerAttributes(RepositoryDocument document) {
    LinkedHashMap<String, Object> attributes = new LinkedHashMap<>();
    Integer connectorPort = intValue(nested(value(document, "docker"), "httpPort"));
    if (connectorPort == null) {
      connectorPort = intValue(nested(nested(value(document, "attributes"), "docker"), "connectorPort"));
    }
    attributes.put("connectorEnabled", connectorPort != null);
    putIfNotNull(attributes, "connectorPort", connectorPort);
    return Map.copyOf(attributes);
  }

  private static Object nested(Object value, String key) {
    if (!(value instanceof Map<?, ?> map)) {
      return null;
    }
    return map.get(key);
  }

  private static String normalizeWritePolicy(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    return value.trim().replace('-', '_').toUpperCase(Locale.ROOT);
  }

  private static String prefixFor(String basePrefix, String sourceName, String templateName) {
    String base = basePrefix == null ? "" : basePrefix.trim();
    if (sourceName == null || sourceName.equals(templateName)) {
      return base;
    }
    if (base.isEmpty()) {
      return sourceName;
    }
    return base.replaceAll("/+$", "") + "/" + sourceName;
  }

  private static void putIfNotNull(Map<String, Object> map, String key, Object value) {
    if (value != null) {
      map.put(key, value);
    }
  }

  private static Boolean boolOrNull(Object value) {
    if (value == null) {
      return null;
    }
    if (value instanceof Boolean booleanValue) {
      return booleanValue;
    }
    return Boolean.parseBoolean(String.valueOf(value));
  }

  private static boolean bool(Object value, boolean fallback) {
    Boolean parsed = boolOrNull(value);
    return parsed == null ? fallback : parsed;
  }

  private static Integer intValue(Object value) {
    if (value == null) {
      return null;
    }
    if (value instanceof Number number) {
      return number.intValue();
    }
    try {
      return Integer.parseInt(String.valueOf(value));
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static String upper(String value) {
    return value == null ? null : value.toUpperCase(Locale.ROOT);
  }

  private static String string(Object value) {
    if (value == null) {
      return null;
    }
    String text = String.valueOf(value).trim();
    return text.isEmpty() ? null : text;
  }

  private static String defaultString(String value, String fallback) {
    String normalized = string(value);
    return normalized == null ? fallback : normalized;
  }

  private static String firstNonBlank(String... values) {
    for (String value : values) {
      String normalized = string(value);
      if (normalized != null) {
        return normalized;
      }
    }
    return null;
  }

  public record NexusMigrationRequest(
      String sourceBaseUrl,
      String sourceUsername,
      String sourcePassword,
      String sourceNexusVersion,
      boolean dryRun,
      NexusMigrationTargetBlobStore targetBlobStore) {
  }

  public record NexusMigrationTargetBlobStore(
      String name,
      String type,
      String endpoint,
      String region,
      String bucket,
      String prefix,
      Map<String, Object> attributes) {

    public NexusMigrationTargetBlobStore {
      attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
    }

    static NexusMigrationTargetBlobStore defaultS3() {
      return new NexusMigrationTargetBlobStore("default", "s3", null, null, null, "", Map.of());
    }
  }

  public record NexusMigrationPreflight(
      int blobStores,
      int repositories,
      int supportedRepositories,
      int unsupportedRepositories,
      List<BlobStoreMigrationPlan> blobStorePlans,
      List<RepositoryMigrationPlan> repositoriesToMigrate,
      List<UnsupportedRepository> unsupported,
      List<GroupRepositoryMigrationPlan> groupRepositories,
      List<ProxyRemoteRisk> proxyRemoteRisks,
      NexusSecurityPreflight security,
      int users,
      List<String> passwordResetRequiredUsers,
      List<String> warnings,
      NexusSourceProfile sourceProfile,
      NexusMigrationPlan migrationPlan,
      NexusRoutingRuleMigration.Plan routingRules) {

    public NexusMigrationPreflight {
      routingRules = routingRules == null ? new NexusRoutingRuleMigration.Plan(List.of(), List.of(), List.of(), "") : routingRules;
      blobStorePlans = blobStorePlans == null ? List.of() : List.copyOf(blobStorePlans);
      repositoriesToMigrate = repositoriesToMigrate == null ? List.of() : List.copyOf(repositoriesToMigrate);
      unsupported = unsupported == null ? List.of() : List.copyOf(unsupported);
      groupRepositories = groupRepositories == null ? List.of() : List.copyOf(groupRepositories);
      proxyRemoteRisks = proxyRemoteRisks == null ? List.of() : List.copyOf(proxyRemoteRisks);
      security = security == null ? NexusSecurityPreflight.empty() : security;
      passwordResetRequiredUsers = passwordResetRequiredUsers == null
          ? List.of()
          : List.copyOf(passwordResetRequiredUsers);
      warnings = warnings == null ? List.of() : List.copyOf(warnings);
      sourceProfile = sourceProfile == null
          ? NexusSourceProfile.fromInventory(new NexusInventory(List.of(), List.of(), null, List.of()), null)
          : sourceProfile;
      migrationPlan = migrationPlan == null
          ? new MigrationPlanBuilder().build(sourceProfile, new MigrationScope(List.of(), true, false))
          : migrationPlan;
    }

    public NexusMigrationPreflight(
        int blobStores, int repositories, int supportedRepositories, int unsupportedRepositories,
        List<BlobStoreMigrationPlan> blobStorePlans, List<RepositoryMigrationPlan> repositoriesToMigrate,
        List<UnsupportedRepository> unsupported, List<GroupRepositoryMigrationPlan> groupRepositories,
        List<ProxyRemoteRisk> proxyRemoteRisks, NexusSecurityPreflight security, int users,
        List<String> passwordResetRequiredUsers, List<String> warnings,
        NexusSourceProfile sourceProfile, NexusMigrationPlan migrationPlan) {
      this(blobStores, repositories, supportedRepositories, unsupportedRepositories, blobStorePlans,
          repositoriesToMigrate, unsupported, groupRepositories, proxyRemoteRisks, security, users,
          passwordResetRequiredUsers, warnings, sourceProfile, migrationPlan, null);
    }

    public NexusMigrationPreflight(
        int blobStores,
        int repositories,
        int supportedRepositories,
        int unsupportedRepositories,
        List<BlobStoreMigrationPlan> blobStorePlans,
        List<RepositoryMigrationPlan> repositoriesToMigrate,
        List<UnsupportedRepository> unsupported,
        List<GroupRepositoryMigrationPlan> groupRepositories,
        List<ProxyRemoteRisk> proxyRemoteRisks,
        NexusSecurityPreflight security,
        int users,
        List<String> passwordResetRequiredUsers,
        List<String> warnings) {
      this(
          blobStores,
          repositories,
          supportedRepositories,
          unsupportedRepositories,
          blobStorePlans,
          repositoriesToMigrate,
          unsupported,
          groupRepositories,
          proxyRemoteRisks,
          security,
          users,
          passwordResetRequiredUsers,
          warnings,
          null,
          null);
    }
  }

  public record BlobStoreMigrationPlan(
      String sourceName,
      String sourceType,
      String targetName,
      String targetType,
      String targetEndpoint,
      String targetRegion,
      String targetBucket,
      String targetPrefix) {
  }

  public record RepositoryMigrationPlan(
      String name,
      String format,
      String type,
      String recipe,
      String blobStoreName,
      boolean online,
      String remoteUrl) {
  }

  public record UnsupportedRepository(
      String name,
      String format,
      String type,
      String reason) {
  }

  public record GroupRepositoryMigrationPlan(
      String repository,
      String format,
      List<String> members) {

    public GroupRepositoryMigrationPlan {
      members = members == null ? List.of() : List.copyOf(members);
    }
  }

  public record ProxyRemoteRisk(
      String repository,
      String format,
      String remoteUrl,
      String status) {
  }

  public record NexusSecurityPreflight(
      int contentSelectors,
      int privileges,
      int roles,
      int users,
      int userRoleMappings,
      int realms,
      int apiKeys,
      int repositoryTargets,
      SecurityAnonymousPlan anonymous,
      List<SecurityUserPlan> userDetails,
      List<SecurityRolePlan> roleDetails,
      List<SecurityUserRoleMappingPlan> userRoleMappingDetails,
      List<SecurityApiKeyPlan> apiKeyDetails,
      List<SecurityContentSelectorPlan> contentSelectorDetails,
      List<String> realmOrder,
      NexusUserTokenReport userTokens) {

    public NexusSecurityPreflight {
      userDetails = userDetails == null ? List.of() : List.copyOf(userDetails);
      roleDetails = roleDetails == null ? List.of() : List.copyOf(roleDetails);
      userRoleMappingDetails = userRoleMappingDetails == null ? List.of() : List.copyOf(userRoleMappingDetails);
      apiKeyDetails = apiKeyDetails == null ? List.of() : List.copyOf(apiKeyDetails);
      contentSelectorDetails = contentSelectorDetails == null ? List.of() : List.copyOf(contentSelectorDetails);
      realmOrder = realmOrder == null ? List.of() : List.copyOf(realmOrder);
      userTokens = userTokens == null ? NexusUserTokenReport.of(null) : userTokens;
    }

    static NexusSecurityPreflight empty() {
      return new NexusSecurityPreflight(
          0,
          0,
          0,
          0,
          0,
          0,
          0,
          0,
          null,
          List.of(),
          List.of(),
          List.of(),
          List.of(),
          List.of(),
          List.of(),
          null);
    }
  }

  public record SecurityAnonymousPlan(
      boolean enabled,
      String userSource,
      String userId,
      String realmName) {
  }

  public record SecurityUserPlan(
      String source,
      String userId,
      String status,
      String email,
      boolean passwordHashPresent) {
  }

  public record SecurityRolePlan(
      String id,
      String source,
      String name,
      boolean readOnly,
      List<String> privileges,
      List<String> childRoles) {

    public SecurityRolePlan {
      privileges = privileges == null ? List.of() : List.copyOf(privileges);
      childRoles = childRoles == null ? List.of() : List.copyOf(childRoles);
    }
  }

  public record SecurityUserRoleMappingPlan(
      String source,
      String userId,
      List<String> roles) {

    public SecurityUserRoleMappingPlan {
      roles = roles == null ? List.of() : List.copyOf(roles);
    }
  }

  public record SecurityApiKeyPlan(
      String domain,
      String ownerSource,
      String ownerUserId,
      String displayName,
      String status,
      boolean rawKeyPresent) {
  }

  public record SecurityContentSelectorPlan(
      String name,
      String type,
      String format,
      String expression) {
  }

  public record ConfigMigrationCounts(
      int blobStores,
      int repositories,
      int unsupportedRepositories,
      int proxyRepositories,
      int groupRepositories,
      int routingRules,
      int routingRuleBindings) {
    public ConfigMigrationCounts(int blobStores, int repositories, int unsupportedRepositories,
        int proxyRepositories, int groupRepositories) {
      this(blobStores, repositories, unsupportedRepositories, proxyRepositories, groupRepositories, 0, 0);
    }
  }

  public record NexusMigrationResult(
      long jobId,
      String status,
      boolean dryRun,
      NexusMigrationPreflight preflight,
      ConfigMigrationCounts config,
      NexusSecurityMigrationResult apiSecurity,
      List<String> passwordResetRequiredUsers,
      NexusMigrationValidation validation) {

    public NexusMigrationResult {
      passwordResetRequiredUsers = passwordResetRequiredUsers == null
          ? List.of()
          : List.copyOf(passwordResetRequiredUsers);
    }

    public Map<String, Object> toSummary() {
      LinkedHashMap<String, Object> summary = new LinkedHashMap<>();
      summary.put("jobId", jobId);
      summary.put("status", status);
      summary.put("dryRun", dryRun);
      summary.put("config", config);
      summary.put("apiSecurity", apiSecurity);
      summary.put("passwordResetRequiredUsers", passwordResetRequiredUsers);
      summary.put("validation", validation);
      summary.put("preflight", preflight);
      return summary;
    }
  }

  public record NexusMigrationValidation(
      boolean failed,
      List<String> manualActions,
      List<ValidationCheck> checks) {

    public NexusMigrationValidation {
      manualActions = manualActions == null ? List.of() : List.copyOf(manualActions);
      checks = checks == null ? List.of() : List.copyOf(checks);
    }
  }

  public record ValidationCheck(
      String scope,
      String name,
      String status,
      String message,
      List<String> details) {

    public ValidationCheck {
      details = details == null ? List.of() : List.copyOf(details);
    }
  }

  private enum ValidationStatus {
    PASS,
    FAIL,
    MANUAL,
    SKIPPED
  }

  private static final class NoopSecurityMigrationWriter implements NexusSecurityMigrationWriter {
    @Override
    public void upsertRepositoryTarget(
        com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityRepositoryTargetRecord record) {
    }

    @Override
    public void upsertPrivilege(
        com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityPrivilegeRecord record) {
    }

    @Override
    public void upsertRole(
        com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityRoleRecord record) {
    }

    @Override
    public void replaceRolePrivileges(String roleId, List<String> privilegeIds) {
    }

    @Override
    public void replaceRoleInheritance(String roleId, List<String> childRoleIds) {
    }

    @Override
    public void upsertUser(
        com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityUserRecord record) {
    }

    @Override
    public void replaceUserRoles(String source, String userId, List<String> roleIds) {
    }

    @Override
    public void upsertRealm(
        com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityRealmRecord record) {
    }

    @Override
    public void updateRealmConfig(List<String> activeRealmIds) {
    }

    @Override
    public void upsertAnonymousConfig(
        com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityAnonymousConfigRecord record) {
    }

    @Override
    public void upsertApiKey(
        com.github.klboke.kkrepo.persistence.jdbc.api.model.ApiKeyRecord record) {
    }
  }
}
