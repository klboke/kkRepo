package com.github.klboke.kkrepo.server.repositories;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.ArchSigningKeyDao;
import com.github.klboke.kkrepo.server.arch.ArchService;
import com.github.klboke.kkrepo.server.arch.ArchSigningService;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.AlpineSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryNotFoundException;
import com.github.klboke.kkrepo.server.catalog.RepositoryView;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.SecurityAuthenticationService;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.bouncycastle.bcpg.ArmoredOutputStream;
import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags;
import org.bouncycastle.openpgp.PGPKeyRingGenerator;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentSignerBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPDigestCalculatorProviderBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPKeyPair;
import org.bouncycastle.openpgp.operator.jcajce.JcePBESecretKeyEncryptorBuilder;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Exercises the Arch signing key endpoints over HTTP with the real key and encryption code. */
class RepositoriesControllerArchTest {
  private static final String READ = "nexus:repository-admin:arch:arch:read";
  private static final String EDIT = "nexus:repository-admin:arch:arch:edit";
  private static final String PASSPHRASE = "correct-horse-battery";
  private static final ObjectMapper JSON = new ObjectMapper();

  private final InMemoryKeys keys = new InMemoryKeys();

  @Test
  void aRepositoryWithoutAKeyAnswersAnExplicitJsonStatusAndNoPublicKey() throws Exception {
    MockMvc mvc = mvc(RepositoryType.HOSTED, READ);

    MockHttpServletResponse response = mvc.perform(as("reader", get(path("status"))))
        .andExpect(status().isOk()).andReturn().getResponse();
    assertEquals(JSON.readTree("{\"configured\":false}"),
        JSON.readTree(response.getContentAsString()));

    String missing = mvc.perform(as("reader", get(path("public-key"))))
        .andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();
    assertEquals("No Arch Linux signing key is configured",
        JSON.readTree(missing).path("message").textValue());
  }

  @Test
  void aGeneratedKeyIsReportedAndDownloadableWithoutItsPrivatePart() throws Exception {
    for (RepositoryType type : List.of(RepositoryType.HOSTED, RepositoryType.GROUP)) {
      keys.rows.clear();
      MockMvc mvc = mvc(type, READ, EDIT);

      JsonNode rotated = JSON.readTree(mvc.perform(rotate(Map.of("generate", true)))
          .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
      assertEquals(Set.of("revision", "keyId", "fingerprint", "createdAt"), fields(rotated));
      assertEquals(1, rotated.path("revision").intValue());

      JsonNode reported = JSON.readTree(mvc.perform(as("admin", get(path("status"))))
          .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
      assertEquals(Set.of("configured", "revision", "keyId", "fingerprint", "createdAt"),
          fields(reported));
      assertTrue(reported.path("configured").booleanValue());
      assertEquals(rotated.path("fingerprint"), reported.path("fingerprint"));
      assertEquals(rotated.path("keyId"), reported.path("keyId"));

      MockHttpServletResponse armor = mvc.perform(as("admin", get(path("public-key"))))
          .andExpect(status().isOk()).andReturn().getResponse();
      assertEquals("application/pgp-keys", armor.getContentType());
      assertTrue(armor.getContentAsString().contains("BEGIN PGP PUBLIC KEY BLOCK"));
      assertFalse(armor.getContentAsString().contains("PRIVATE KEY"));
      assertFalse(keys.rows.getFirst().encryptedPrivateKey().contains("PRIVATE KEY"));
    }
  }

  @Test
  void anImportedKeyKeepsItsFingerprintAndNeverEchoesItsSecrets() throws Exception {
    ImportableKey key = importableKey();
    MockMvc mvc = mvc(RepositoryType.HOSTED, READ, EDIT);

    String body = mvc.perform(rotate(
            Map.of("privateKey", key.privateArmor(), "passphrase", PASSPHRASE)))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

    assertEquals(key.fingerprint(), JSON.readTree(body).path("fingerprint").textValue());
    assertNoSecret(key, body);
    assertNoSecret(key, keys.rows.getFirst().encryptedPrivateKey());
    for (String endpoint : List.of("status", "public-key")) {
      assertNoSecret(key, mvc.perform(as("admin", get(path(endpoint))))
          .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }
  }

  @Test
  void unusableKeysAreRejectedAsBadRequestsWithoutReplacingTheActiveKey() throws Exception {
    ImportableKey key = importableKey();
    MockMvc mvc = mvc(RepositoryType.HOSTED, READ, EDIT);
    mvc.perform(rotate(Map.of("generate", true))).andExpect(status().isOk());

    for (Map<String, Object> body : List.<Map<String, Object>>of(
        Map.of("privateKey", key.privateArmor(), "passphrase", "wrong-passphrase"),
        Map.of("privateKey", key.privateArmor()),
        Map.of("privateKey", "not an OpenPGP key"),
        Map.of("privateKey", key.privateArmor(), "generate", true),
        Map.of("privateKey", " "),
        Map.of("generate", false))) {
      MockHttpServletResponse response = mvc.perform(rotate(body))
          .andExpect(status().isBadRequest()).andReturn().getResponse();
      assertFalse(JSON.readTree(response.getContentAsString()).path("message").asText().isBlank());
      assertNoSecret(key, response.getContentAsString());
      assertFalse(response.getContentAsString().contains("wrong-passphrase"));
    }
    assertEquals(1, keys.rows.size());
  }

  @Test
  void readingNeedsRepositoryReadAndRotatingNeedsRepositoryEdit() throws Exception {
    MockMvc readOnly = mvc(RepositoryType.HOSTED, READ);
    readOnly.perform(as("reader", get(path("status")))).andExpect(status().isOk());
    readOnly.perform(rotate(Map.of("generate", true))).andExpect(status().isForbidden());

    MockMvc editOnly = mvc(RepositoryType.HOSTED, EDIT);
    editOnly.perform(as("editor", get(path("status")))).andExpect(status().isForbidden());
    editOnly.perform(as("editor", get(path("public-key")))).andExpect(status().isForbidden());

    MockMvc anonymous = mvc(RepositoryType.HOSTED, READ, EDIT);
    anonymous.perform(get(path("status"))).andExpect(status().isUnauthorized());
    anonymous.perform(get(path("public-key"))).andExpect(status().isUnauthorized());
    anonymous.perform(put(path("signing-key")).contentType(MediaType.APPLICATION_JSON)
        .content("{\"generate\":true}")).andExpect(status().isUnauthorized());

    assertTrue(keys.rows.isEmpty());
  }

  @Test
  void onlyArchHostedAndGroupRepositoriesOwnASigningKey() throws Exception {
    String proxy = mvc(RepositoryType.PROXY, READ, EDIT).perform(rotate(Map.of("generate", true)))
        .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
    assertTrue(proxy.contains("pass through upstream signatures"));

    MockMvc npm = mvc(view(RepositoryFormat.NPM, RepositoryType.HOSTED), true, READ, EDIT);
    String foreign = npm.perform(as("admin", get(path("status"))))
        .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
    assertTrue(foreign.contains("not an Arch Linux repository"));

    mvc(RepositoryType.HOSTED, READ)
        .perform(as("admin", get("/internal/repositories/missing/arch/status")))
        .andExpect(status().isNotFound());
    assertTrue(keys.rows.isEmpty());
  }

  @Test
  void aNodeWithoutTheArchRuntimeAnswersServiceUnavailable() throws Exception {
    mvc(view(RepositoryFormat.ARCH, RepositoryType.HOSTED), false, READ)
        .perform(as("reader", get(path("status"))))
        .andExpect(status().isServiceUnavailable());
  }

  private MockMvc mvc(RepositoryType type, String... permissions) {
    return mvc(view(RepositoryFormat.ARCH, type), true, permissions);
  }

  private MockMvc mvc(RepositoryView view, boolean archAvailable, String... permissions) {
    RepositoryService service = mock(RepositoryService.class);
    when(service.get("arch")).thenReturn(view);
    when(service.get("missing")).thenThrow(new RepositoryNotFoundException("missing"));
    SecurityManagementService security = mock(SecurityManagementService.class);
    when(security.decide(any(PermissionSubject.class), any(String.class)))
        .thenAnswer(call -> List.of(permissions).contains(call.<String>getArgument(1))
            ? AccessDecision.allow() : AccessDecision.deny("missing permission"));
    SecurityAuthenticationService authentication = mock(SecurityAuthenticationService.class);
    when(authentication.authenticate(any())).thenReturn(Optional.empty());
    RepositoriesController controller =
        new RepositoriesController(service, authentication, security);
    if (archAvailable) {
      RepositoryRuntimeRegistry runtimes = mock(RepositoryRuntimeRegistry.class);
      when(runtimes.resolve("arch")).thenReturn(Optional.of(new RepositoryRuntime(
          1L, "arch", view.format(), view.type(), view.recipe(), true, 7L, "ALLOW", null, null,
          true, null, null, null, null, null, List.of())));
      controller.setArchManagement(
          new ArchService(null, null, null, null, null, new ArchSigningService(keys)), runtimes);
    }
    return MockMvcBuilders.standaloneSetup(controller).build();
  }

  private static String path(String endpoint) {
    return "/internal/repositories/arch/arch/" + endpoint;
  }

  private static MockHttpServletRequestBuilder rotate(Map<String, Object> body) throws Exception {
    return as("admin", put(path("signing-key")).contentType(MediaType.APPLICATION_JSON)
        .content(JSON.writeValueAsString(body)));
  }

  private static MockHttpServletRequestBuilder as(
      String user, MockHttpServletRequestBuilder request) {
    return request.requestAttr(AuthenticatedSubject.REQUEST_ATTRIBUTE, new AuthenticatedSubject(
        "Local", user, "local", null, new PermissionSubject("Local", user, Set.of(), null)));
  }

  private static Set<String> fields(JsonNode node) {
    Set<String> names = new TreeSet<>();
    node.fieldNames().forEachRemaining(names::add);
    return names;
  }

  private static void assertNoSecret(ImportableKey key, String text) {
    assertFalse(text.contains(PASSPHRASE));
    assertFalse(text.contains("PRIVATE KEY"));
    // The first lines only encode the public part; this one lies inside the secret part.
    assertFalse(text.contains(key.privateArmor().lines().skip(12).findFirst().orElseThrow()));
  }

  private static RepositoryView view(RepositoryFormat format, RepositoryType type) {
    return new RepositoryView(
        1L, "arch", format.id() + "-" + type.name().toLowerCase(Locale.ROOT), format, type, true,
        "default", true, "/repository/arch/", null, null, null, null, null, null,
        null, (AlpineSettings) null);
  }

  private static ImportableKey importableKey() throws Exception {
    KeyPairGenerator rsa = KeyPairGenerator.getInstance("RSA");
    rsa.initialize(2048);
    var pair = new JcaPGPKeyPair(PGPPublicKey.RSA_SIGN, rsa.generateKeyPair(), new Date());
    var sha1 = new JcaPGPDigestCalculatorProviderBuilder().build().get(HashAlgorithmTags.SHA1);
    var rings = new PGPKeyRingGenerator(
        PGPSignature.POSITIVE_CERTIFICATION, pair, "maintainer <maintainer@example.test>", sha1,
        null, null,
        new JcaPGPContentSignerBuilder(pair.getPublicKey().getAlgorithm(), HashAlgorithmTags.SHA256),
        new JcePBESecretKeyEncryptorBuilder(SymmetricKeyAlgorithmTags.AES_256, sha1)
            .build(PASSPHRASE.toCharArray()));
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ArmoredOutputStream armor = new ArmoredOutputStream(bytes)) {
      rings.generateSecretKeyRing().encode(armor);
    }
    return new ImportableKey(bytes.toString(StandardCharsets.UTF_8),
        HexFormat.of().withUpperCase().formatHex(pair.getPublicKey().getFingerprint()));
  }

  private record ImportableKey(String privateArmor, String fingerprint) {
  }

  private static final class InMemoryKeys implements ArchSigningKeyDao {
    private final List<SigningKey> rows = new ArrayList<>();

    @Override
    public Optional<SigningKey> findActiveSigningKey(long repositoryId) {
      return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getLast());
    }

    @Override
    public Optional<SigningKey> findSigningKey(long repositoryId, int revision) {
      return rows.stream().filter(key -> key.revision() == revision).findFirst();
    }

    @Override
    public List<SigningKey> listSigningKeys(long repositoryId, int limit) {
      return rows.reversed().stream().limit(limit).toList();
    }

    @Override
    public int nextRevisionLocked(long repositoryId) {
      return rows.size() + 1;
    }

    @Override
    public void insertSigningKey(SigningKey key) {
      rows.add(key);
    }
  }
}
