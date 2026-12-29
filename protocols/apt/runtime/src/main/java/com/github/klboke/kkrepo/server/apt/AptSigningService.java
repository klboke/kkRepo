package com.github.klboke.kkrepo.server.apt;

import com.github.klboke.kkrepo.core.security.EncryptionSecrets;
import com.github.klboke.kkrepo.core.security.OpenPgpKeyIds;
import com.github.klboke.kkrepo.core.security.SecretCipher;
import com.github.klboke.kkrepo.core.security.TerraformSigningKeyMaterial;
import com.github.klboke.kkrepo.persistence.jdbc.api.AptRegistryDao;
import com.github.klboke.kkrepo.server.coordination.FencedLeaseManager;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.signing.OpenPgpSigner.ParsedKey;
import com.github.klboke.kkrepo.server.runtime.signing.OpenPgpSigner;
import com.github.klboke.kkrepo.server.runtime.signing.RepositoryCryptoProvider;
import java.io.ByteArrayOutputStream;
import java.security.KeyPairGenerator;
import java.security.Provider;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Date;
import java.util.HexFormat;
import org.bouncycastle.bcpg.ArmoredOutputStream;
import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags;
import org.bouncycastle.bcpg.sig.KeyFlags;
import org.bouncycastle.openpgp.PGPKeyPair;
import org.bouncycastle.openpgp.PGPKeyRingGenerator;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureSubpacketGenerator;
import org.bouncycastle.openpgp.operator.PGPDigestCalculator;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentSignerBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPDigestCalculatorProviderBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPKeyPair;
import org.bouncycastle.openpgp.operator.jcajce.JcePBESecretKeyEncryptorBuilder;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Repository-scoped OpenPGP key lifecycle and APT clear/detached signatures. */
@Service
public final class AptSigningService {
  static {
    RepositoryCryptoProvider.current();
  }

  private final AptRegistryDao registry;
  private final AptLeaseManager leases;

  AptSigningService(AptRegistryDao registry, AptLeaseManager leases) {
    this.registry = registry;
    this.leases = leases;
  }

  SigningMaterial active(RepositoryRuntime runtime) {
    AptRegistryDao.SigningKey row = registry.findActiveSigningKey(runtime.id()).orElse(null);
    if (row == null) {
      try (FencedLeaseManager.Lease lease = leases.acquire("apt:key:" + runtime.id())) {
        lease.assertHeld();
        row = registry.findActiveSigningKey(runtime.id()).orElseGet(() -> create(runtime));
      }
    }
    return material(row);
  }

  AptRegistryDao.SigningKey rotate(
      RepositoryRuntime runtime, String privateKeyArmor, String passphrase) {
    if (privateKeyArmor == null || privateKeyArmor.isBlank()) {
      throw new IllegalArgumentException("APT private signing key is required");
    }
    try (FencedLeaseManager.Lease lease = leases.acquire("apt:key:" + runtime.id())) {
      lease.assertHeld();
      ParsedKey parsed = OpenPgpSigner.parse(privateKeyArmor, passphrase == null ? "" : passphrase);
      return storeImported(runtime.id(), registry.findActiveSigningKey(runtime.id()).orElse(null),
          parsed, privateKeyArmor, passphrase);
    }
  }

  /**
   * Called in the repository write transaction. The repository row is already locked, so do not
   * wait for an independent key rotation that may itself need the repository foreign key.
   */
  public boolean importIfChanged(long repositoryId, String privateKeyArmor, String passphrase) {
    ParsedKey parsed = OpenPgpSigner.parse(privateKeyArmor, passphrase == null ? "" : passphrase);
    try (var lease = leases.tryAcquire("apt:key:" + repositoryId).orElseThrow(() ->
        new ResponseStatusException(HttpStatus.CONFLICT, "APT signing key is being updated. Retry the request"))) {
      lease.assertHeld();
      var active = registry.lockActiveSigningKey(repositoryId).orElse(null);
      // Terraform sends the signing block on every PUT, even for an unrelated settings change.
      if (active != null && parsed.fingerprint().equals(active.fingerprint())
          && parsed.publicArmor().equals(active.publicKey())) {
        return false;
      }
      storeImported(repositoryId, active, parsed, privateKeyArmor, passphrase);
      return true;
    }
  }

  private AptRegistryDao.SigningKey storeImported(long repositoryId, AptRegistryDao.SigningKey active,
      ParsedKey parsed, String privateKeyArmor, String passphrase) {
    String encrypted = cipher().encrypt(TerraformSigningKeyMaterial.encode(
        privateKeyArmor, passphrase == null ? "" : passphrase));
    var row = new AptRegistryDao.SigningKey(
        repositoryId, active == null ? 1 : active.revision() + 1, parsed.keyId(), parsed.fingerprint(),
        encrypted, parsed.publicArmor(), true, Instant.now());
    registry.insertSigningKey(row);
    return row;
  }

  AptRegistryDao.SigningKey rotateGenerated(RepositoryRuntime runtime) {
    try (FencedLeaseManager.Lease lease = leases.acquire("apt:key:" + runtime.id())) {
      lease.assertHeld();
      Generated generated = generate(runtime.name());
      int revision = registry.findActiveSigningKey(runtime.id())
          .map(key -> key.revision() + 1).orElse(1);
      String encrypted = cipher().encrypt(TerraformSigningKeyMaterial.encode(
          generated.privateArmor(), ""));
      AptRegistryDao.SigningKey row = new AptRegistryDao.SigningKey(
          runtime.id(), revision, generated.keyId(), generated.fingerprint(), encrypted,
          generated.publicArmor(), true, Instant.now());
      registry.insertSigningKey(row);
      return row;
    }
  }

  SignedRelease sign(byte[] release, SigningMaterial material, Instant createdAt) {
    if (release == null) throw new IllegalArgumentException("APT Release bytes are required");
    try {
      var signer = OpenPgpSigner.open(material.privateArmor(), material.passphrase(), createdAt);
      return new SignedRelease(signer.clearSign(release), signer.detached(release));
    } catch (Exception error) {
      throw new IllegalStateException("Failed to sign APT Release metadata", error);
    }
  }

  private AptRegistryDao.SigningKey create(RepositoryRuntime runtime) {
    AptRegistryDao.SigningKey current = registry.findActiveSigningKey(runtime.id()).orElse(null);
    if (current != null) return current;
    Generated generated = generate(runtime.name());
    String encrypted = cipher().encrypt(TerraformSigningKeyMaterial.encode(
        generated.privateArmor(), ""));
    AptRegistryDao.SigningKey row = new AptRegistryDao.SigningKey(
        runtime.id(), 1, generated.keyId(), generated.fingerprint(), encrypted,
        generated.publicArmor(), true, Instant.now());
    try {
      registry.insertSigningKey(row);
      return row;
    } catch (DuplicateKeyException race) {
      return registry.findActiveSigningKey(runtime.id()).orElseThrow(() -> race);
    }
  }

  private SigningMaterial material(AptRegistryDao.SigningKey row) {
    String decrypted = cipher().decrypt(row.encryptedPrivateKey());
    TerraformSigningKeyMaterial.Material material = TerraformSigningKeyMaterial.decode(decrypted);
    return new SigningMaterial(
        row.revision(), row.keyId(), row.fingerprint(), row.publicKey(),
        material.privateKeyArmor(), material.passphrase());
  }

  private static Generated generate(String repositoryName) {
    try {
      Provider provider = RepositoryCryptoProvider.current();
      KeyPairGenerator rsa = provider == null
          ? KeyPairGenerator.getInstance("RSA")
          : KeyPairGenerator.getInstance("RSA", provider);
      rsa.initialize(3072, new SecureRandom());
      PGPKeyPair pair = new JcaPGPKeyPair(
          PGPPublicKey.RSA_SIGN, rsa.generateKeyPair(), new Date());
      JcaPGPDigestCalculatorProviderBuilder digestBuilder =
          new JcaPGPDigestCalculatorProviderBuilder();
      if (provider != null) digestBuilder.setProvider(provider);
      PGPDigestCalculator sha1 = digestBuilder.build().get(HashAlgorithmTags.SHA1);
      PGPSignatureSubpacketGenerator certification = new PGPSignatureSubpacketGenerator();
      certification.setKeyFlags(false, KeyFlags.CERTIFY_OTHER | KeyFlags.SIGN_DATA);
      JcaPGPContentSignerBuilder signer = new JcaPGPContentSignerBuilder(
          pair.getPublicKey().getAlgorithm(), HashAlgorithmTags.SHA256);
      JcePBESecretKeyEncryptorBuilder encryptor = new JcePBESecretKeyEncryptorBuilder(
          SymmetricKeyAlgorithmTags.AES_256, sha1);
      if (provider != null) {
        signer.setProvider(provider);
        encryptor.setProvider(provider);
      }
      PGPKeyRingGenerator rings = new PGPKeyRingGenerator(
          PGPSignature.POSITIVE_CERTIFICATION,
          pair,
          "kkRepo APT <apt@" + repositoryName + ">",
          sha1,
          certification.generate(),
          null,
          signer,
          encryptor.build(new char[0]));
      ByteArrayOutputStream publicBytes = new ByteArrayOutputStream();
      try (ArmoredOutputStream armor = new ArmoredOutputStream(publicBytes)) {
        rings.generatePublicKeyRing().encode(armor);
      }
      ByteArrayOutputStream privateBytes = new ByteArrayOutputStream();
      try (ArmoredOutputStream armor = new ArmoredOutputStream(privateBytes)) {
        rings.generateSecretKeyRing().encode(armor);
      }
      String keyId = OpenPgpKeyIds.format(pair.getKeyID());
      String fingerprint = HexFormat.of().withUpperCase().formatHex(
          pair.getPublicKey().getFingerprint());
      return new Generated(
          keyId, fingerprint,
          publicBytes.toString(java.nio.charset.StandardCharsets.UTF_8),
          privateBytes.toString(java.nio.charset.StandardCharsets.UTF_8));
    } catch (Exception error) {
      throw new IllegalStateException("Failed to generate APT repository signing key", error);
    }
  }

  private static SecretCipher cipher() {
    return new SecretCipher(EncryptionSecrets.credentialSecret());
  }

  record SigningMaterial(
      int revision,
      String keyId,
      String fingerprint,
      String publicArmor,
      String privateArmor,
      String passphrase) { }

  record SignedRelease(byte[] inRelease, byte[] detachedSignature) { }

  private record Generated(
      String keyId, String fingerprint, String publicArmor, String privateArmor) { }
}
