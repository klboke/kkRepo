package com.github.klboke.kkrepo.server.arch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.ArchSigningKeyDao;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import org.bouncycastle.bcpg.ArmoredOutputStream;
import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags;
import org.bouncycastle.bcpg.sig.KeyFlags;
import org.bouncycastle.openpgp.PGPKeyPair;
import org.bouncycastle.openpgp.PGPKeyRingGenerator;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPPublicKeyRingCollection;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureList;
import org.bouncycastle.openpgp.PGPSignatureSubpacketGenerator;
import org.bouncycastle.openpgp.PGPUtil;
import org.bouncycastle.openpgp.operator.PGPDigestCalculator;
import org.bouncycastle.openpgp.operator.jcajce.JcaKeyFingerprintCalculator;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentSignerBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentVerifierBuilderProvider;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPDigestCalculatorProviderBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPKeyPair;
import org.bouncycastle.openpgp.operator.jcajce.JcePBESecretKeyEncryptorBuilder;
import org.junit.jupiter.api.Test;

class ArchSigningServiceTest {
  @Test
  void generatesRotatesAndSignsDatabases() throws Exception {
    InMemoryKeys keys = new InMemoryKeys();
    ArchSigningService service = new ArchSigningService(keys);
    RepositoryRuntime runtime = runtime();

    assertTrue(service.active(runtime).isEmpty());
    assertThrows(com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.NotFoundException.class,
        () -> service.publicKeyArmor(runtime));

    ArchSigningKeyDao.SigningKey first = service.rotateGenerated(runtime);
    assertEquals(1, first.revision());
    assertTrue(first.publicKey().contains("BEGIN PGP PUBLIC KEY BLOCK"));
    assertTrue(service.active(runtime).isPresent());

    byte[] database = "generated pacman database".getBytes(StandardCharsets.UTF_8);
    byte[] signature = service.signIfConfigured(runtime, database, Instant.EPOCH).orElseThrow();
    assertTrue(new String(signature, StandardCharsets.UTF_8).contains("BEGIN PGP SIGNATURE"));
    verify(database, signature, first.publicKey());

    ArchSigningKeyDao.SigningKey second = service.rotateGenerated(runtime);
    assertEquals(2, second.revision());
    assertNotEquals(first.fingerprint(), second.fingerprint());
    assertEquals(second.fingerprint(), service.active(runtime).orElseThrow().fingerprint());
    assertEquals(2, service.retained(runtime).size());
    assertTrue(service.publicKeyArmor(runtime).contains(first.publicKey().split("\n")[1]));
  }

  @Test
  void rejectsMalformedKeys() {
    ArchSigningService service = new ArchSigningService(new InMemoryKeys());
    assertThrows(IllegalArgumentException.class,
        () -> service.rotate(runtime(), " ", null));
    assertThrows(IllegalArgumentException.class,
        () -> service.rotate(runtime(), "not a key", ""));
  }

  @Test
  void importsAKeyAndSignsWithIt() throws Exception {
    ArchSigningService service = new ArchSigningService(new InMemoryKeys());
    RepositoryRuntime runtime = runtime();

    ArchSigningKeyDao.SigningKey row = service.rotate(runtime, generatePrivateKeyArmor(), null);

    assertEquals(1, row.revision());
    assertTrue(row.publicKey().contains("BEGIN PGP PUBLIC KEY BLOCK"));
    assertEquals(row.fingerprint(), service.activeRow(runtime).orElseThrow().fingerprint());
    assertEquals(row.fingerprint(), service.status(runtime).fingerprint());
    assertEquals(row.fingerprint(), service.active(runtime).orElseThrow().fingerprint());

    ArchSigningService.SigningMaterial material = service.active(runtime).orElseThrow();
    byte[] signature = service.sign(
        "database".getBytes(StandardCharsets.UTF_8), material, null);
    assertTrue(new String(signature, StandardCharsets.UTF_8)
        .contains("BEGIN PGP SIGNATURE"));
    assertThrows(IllegalArgumentException.class,
        () -> service.sign(null, material, Instant.EPOCH));
  }

  @Test
  void aPassphraseProtectedKeySignsAfterImport() throws Exception {
    ArchSigningService service = new ArchSigningService(new InMemoryKeys());
    ArchSigningKeyDao.SigningKey row = service.rotate(
        runtime(), generatePrivateKeyArmor(Instant.now(), 0, "secret phrase"), "secret phrase");
    byte[] database = "database".getBytes(StandardCharsets.UTF_8);

    byte[] signature =
        service.signIfConfigured(runtime(), database, Instant.EPOCH).orElseThrow();

    verify(database, signature, row.publicKey());
  }

  @Test
  void keysThatCannotSignNowAreRefusedAtImport() throws Exception {
    InMemoryKeys keys = new InMemoryKeys();
    ArchSigningService service = new ArchSigningService(keys);
    Instant now = Instant.now();
    ArchSigningKeyDao.SigningKey valid =
        new ArchSigningService(new InMemoryKeys()).rotateGenerated(runtime());

    assertImportRefused(service, "Arch Linux signing key is expired",
        generatePrivateKeyArmor(now.minusSeconds(172_800), 86_400, ""), "");
    assertImportRefused(service, "Arch Linux signing key creation time is in the future",
        generatePrivateKeyArmor(now.plusSeconds(86_400), 0, ""), "");
    assertImportRefused(service, "Invalid Arch Linux OpenPGP private key",
        generatePrivateKeyArmor(now, 0, "secret phrase"), "other phrase");
    // Pasting the public half of a key pair is an easy mistake.
    assertImportRefused(service, "Invalid Arch Linux OpenPGP private key",
        valid.publicKey(), "");
    assertTrue(keys.rows.isEmpty());
  }

  @Test
  void aKeyThatExpiredSinceItsImportNoLongerSigns() throws Exception {
    ArchSigningService.SigningMaterial expired = new ArchSigningService.SigningMaterial(
        1, "id", "fp", "public",
        generatePrivateKeyArmor(Instant.now().minusSeconds(172_800), 86_400, ""), "");

    IllegalStateException error = assertThrows(IllegalStateException.class,
        () -> new ArchSigningService(new InMemoryKeys()).sign(new byte[] {1}, expired, null));
    assertEquals("Arch Linux signing key is expired", error.getCause().getMessage());
  }

  private static void assertImportRefused(
      ArchSigningService service, String message, String armor, String passphrase) {
    assertEquals(message, assertThrows(IllegalArgumentException.class,
        () -> service.rotate(runtime(), armor, passphrase)).getMessage());
  }

  @Test
  void publicKeyArmorSkipsBlankKeysAndSeparatesBlocks() {
    ArchSigningKeyDao keys = mock(ArchSigningKeyDao.class);
    ArchSigningService service = new ArchSigningService(keys);
    RepositoryRuntime runtime = runtime();
    ArchSigningKeyDao.SigningKey active = new ArchSigningKeyDao.SigningKey(
        7L, 2, "id", "fp", "enc", "PUBLIC-ACTIVE", true, Instant.EPOCH);

    assertNull(service.status(runtime));
    when(keys.findActiveSigningKey(7L)).thenReturn(Optional.of(active));
    when(keys.listSigningKeys(7L, 2)).thenReturn(List.of(
        active,
        new ArchSigningKeyDao.SigningKey(7L, 1, "id", "fp", "enc", " \n", false,
            Instant.EPOCH),
        new ArchSigningKeyDao.SigningKey(7L, 0, "id", "fp", "enc", "PUBLIC-OLD\n", false,
            Instant.EPOCH)));
    assertEquals("PUBLIC-ACTIVE\nPUBLIC-OLD\n", service.publicKeyArmor(runtime));

    when(keys.listSigningKeys(7L, 2)).thenReturn(List.of(
        new ArchSigningKeyDao.SigningKey(7L, 2, "id", "fp", "enc", "PUBLIC-ACTIVE\n", true,
            Instant.EPOCH),
        new ArchSigningKeyDao.SigningKey(7L, 1, "id", "fp", "enc", "PUBLIC-OLD", false,
            Instant.EPOCH)));
    assertEquals("PUBLIC-ACTIVE\nPUBLIC-OLD", service.publicKeyArmor(runtime));
  }

  @Test
  void publicKeyArmorFailsWhenRetainedKeysAreEmpty() {
    ArchSigningKeyDao keys = mock(ArchSigningKeyDao.class);
    when(keys.findActiveSigningKey(7L)).thenReturn(Optional.of(
        new ArchSigningKeyDao.SigningKey(
            7L, 2, "id", "fp", "enc", "PUBLIC", true, Instant.EPOCH)));
    when(keys.listSigningKeys(7L, 2)).thenReturn(List.of());

    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> new ArchSigningService(keys).publicKeyArmor(runtime()));
  }

  private static String generatePrivateKeyArmor() throws Exception {
    return generatePrivateKeyArmor(Instant.now(), 0, "");
  }

  private static String generatePrivateKeyArmor(
      Instant createdAt, long validSeconds, String passphrase) throws Exception {
    KeyPairGenerator rsa = KeyPairGenerator.getInstance("RSA");
    rsa.initialize(2048, new SecureRandom());
    PGPKeyPair pair = new JcaPGPKeyPair(
        PGPPublicKey.RSA_SIGN, rsa.generateKeyPair(), Date.from(createdAt));
    PGPDigestCalculator sha1 =
        new JcaPGPDigestCalculatorProviderBuilder().build().get(HashAlgorithmTags.SHA1);
    PGPSignatureSubpacketGenerator certification = new PGPSignatureSubpacketGenerator();
    certification.setKeyFlags(false, KeyFlags.CERTIFY_OTHER | KeyFlags.SIGN_DATA);
    if (validSeconds > 0) certification.setKeyExpirationTime(false, validSeconds);
    JcaPGPContentSignerBuilder signer = new JcaPGPContentSignerBuilder(
        pair.getPublicKey().getAlgorithm(), HashAlgorithmTags.SHA256);
    JcePBESecretKeyEncryptorBuilder encryptor = new JcePBESecretKeyEncryptorBuilder(
        SymmetricKeyAlgorithmTags.AES_256, sha1);
    PGPKeyRingGenerator rings = new PGPKeyRingGenerator(
        PGPSignature.POSITIVE_CERTIFICATION, pair, "test <test@example.test>", sha1,
        certification.generate(), null, signer, encryptor.build(passphrase.toCharArray()));
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ArmoredOutputStream armor = new ArmoredOutputStream(bytes)) {
      rings.generateSecretKeyRing().encode(armor);
    }
    return bytes.toString(StandardCharsets.UTF_8);
  }

  private static void verify(byte[] data, byte[] signature, String publicArmor) throws Exception {
    PGPPublicKeyRingCollection keys = new PGPPublicKeyRingCollection(
        PGPUtil.getDecoderStream(new ByteArrayInputStream(
            publicArmor.getBytes(StandardCharsets.UTF_8))),
        new JcaKeyFingerprintCalculator());
    PGPSignatureList signatures = (PGPSignatureList) new org.bouncycastle.openpgp.PGPObjectFactory(
        PGPUtil.getDecoderStream(new ByteArrayInputStream(signature)),
        new JcaKeyFingerprintCalculator()).nextObject();
    PGPSignature parsed = signatures.get(0);
    parsed.init(new JcaPGPContentVerifierBuilderProvider(), keys.getPublicKey(parsed.getKeyID()));
    parsed.update(data);
    assertTrue(parsed.verify());
  }

  private static RepositoryRuntime runtime() {
    return new RepositoryRuntime(
        7L, "arch-hosted", RepositoryFormat.ARCH, RepositoryType.HOSTED, "arch-hosted", true,
        1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());
  }

  private static final class InMemoryKeys implements ArchSigningKeyDao {
    private final List<SigningKey> rows = new ArrayList<>();

    @Override
    public Optional<SigningKey> findActiveSigningKey(long repositoryId) {
      return rows.stream().filter(key -> key.repositoryId() == repositoryId && key.active())
          .max(Comparator.comparingInt(SigningKey::revision));
    }

    @Override
    public Optional<SigningKey> findSigningKey(long repositoryId, int revision) {
      return rows.stream()
          .filter(key -> key.repositoryId() == repositoryId && key.revision() == revision)
          .findFirst();
    }

    @Override
    public List<SigningKey> listSigningKeys(long repositoryId, int limit) {
      return rows.stream().filter(key -> key.repositoryId() == repositoryId)
          .sorted(Comparator.comparingInt(SigningKey::revision).reversed())
          .limit(Math.max(1, Math.min(limit, 16))).toList();
    }

    @Override
    public int nextRevisionLocked(long repositoryId) {
      return rows.stream().filter(key -> key.repositoryId() == repositoryId)
          .mapToInt(SigningKey::revision).max().orElse(0) + 1;
    }

    @Override
    public void insertSigningKey(SigningKey key) {
      for (int index = 0; index < rows.size(); index++) {
        SigningKey existing = rows.get(index);
        if (existing.repositoryId() == key.repositoryId()) {
          rows.set(index, new SigningKey(existing.repositoryId(), existing.revision(),
              existing.keyId(), existing.fingerprint(), existing.encryptedPrivateKey(),
              existing.publicKey(), false, existing.createdAt()));
        }
      }
      rows.add(key);
    }
  }
}
