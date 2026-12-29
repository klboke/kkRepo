package com.github.klboke.kkrepo.server.runtime.signing;

import com.github.klboke.kkrepo.core.security.OpenPgpKeyIds;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.security.Provider;
import java.time.Instant;
import java.util.Date;
import java.util.HexFormat;
import java.util.Iterator;
import org.bouncycastle.bcpg.ArmoredOutputStream;
import org.bouncycastle.bcpg.BCPGOutputStream;
import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.openpgp.PGPPrivateKey;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPSecretKey;
import org.bouncycastle.openpgp.PGPSecretKeyRing;
import org.bouncycastle.openpgp.PGPSecretKeyRingCollection;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureGenerator;
import org.bouncycastle.openpgp.PGPSignatureSubpacketGenerator;
import org.bouncycastle.openpgp.PGPUtil;
import org.bouncycastle.openpgp.operator.jcajce.JcaKeyFingerprintCalculator;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentSignerBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcePBESecretKeyDecryptorBuilder;

/** Shared, short-lived OpenPGP signer for APT Release files and Yum repository metadata. */
public final class OpenPgpSigner {
  private final Key key;
  private final Instant signatureTime;

  private OpenPgpSigner(Key key, Instant at) {
    this.key = key;
    Instant created = key.publicKey().getCreationTime().toInstant();
    this.signatureTime = at.isBefore(created) ? created : at;
    requireUsableAt(key.publicKey(), signatureTime);
  }

  public static OpenPgpSigner open(String armor, String passphrase, Instant at) throws Exception {
    return new OpenPgpSigner(signingKey(rings(armor), passphrase), at == null ? Instant.now() : at);
  }

  public byte[] detached(byte[] contents) throws Exception {
    return detached(contents, key, signatureTime);
  }

  public byte[] clearSign(byte[] contents) throws Exception {
    return clearSign(contents, key, signatureTime);
  }

  private static PGPSecretKeyRingCollection rings(String privateArmor) throws Exception {
    return new PGPSecretKeyRingCollection(
        PGPUtil.getDecoderStream(new ByteArrayInputStream(
            privateArmor.getBytes(java.nio.charset.StandardCharsets.UTF_8))),
        new JcaKeyFingerprintCalculator());
  }

  private static Key signingKey(PGPSecretKeyRingCollection rings, String passphrase) throws Exception {
    Iterator<PGPSecretKeyRing> ringIterator = rings.getKeyRings();
    while (ringIterator.hasNext()) {
      Iterator<PGPSecretKey> keys = ringIterator.next().getSecretKeys();
      while (keys.hasNext()) {
        PGPSecretKey candidate = keys.next();
        if (!candidate.isSigningKey() || candidate.getPublicKey().isRevoked()) continue;
        requireUsableAt(candidate.getPublicKey(), Instant.now());
        return unlock(candidate, passphrase);
      }
    }
    throw new IllegalArgumentException("OpenPGP private key does not contain a usable signing key");
  }

  private static Key unlock(PGPSecretKey candidate, String passphrase) throws Exception {
    Provider provider = RepositoryCryptoProvider.current();
    var decryptor = new JcePBESecretKeyDecryptorBuilder();
    if (provider != null) decryptor.setProvider(provider);
    PGPPrivateKey privateKey = candidate.extractPrivateKey(decryptor.build(passphrase.toCharArray()));
    if (privateKey == null) throw new IllegalArgumentException("Missing OpenPGP private key");
    return new Key(candidate.getPublicKey(), privateKey);
  }

  private static byte[] detached(byte[] release, Key key, Instant createdAt) throws Exception {
    PGPSignatureGenerator generator = generator(key, PGPSignature.BINARY_DOCUMENT, createdAt);
    generator.update(release);
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    try (ArmoredOutputStream armor = new ArmoredOutputStream(output)) {
      generator.generate().encode(armor);
    }
    return output.toByteArray();
  }

  private static byte[] clearSign(byte[] release, Key key, Instant createdAt) throws Exception {
    PGPSignatureGenerator generator = generator(
        key, PGPSignature.CANONICAL_TEXT_DOCUMENT, createdAt);
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    try (ArmoredOutputStream armor = new ArmoredOutputStream(output)) {
      armor.beginClearText(HashAlgorithmTags.SHA256);
      armor.write(release);
      updateCleartextSignature(generator, release);
      armor.endClearText();
      try (BCPGOutputStream packets = new BCPGOutputStream(armor)) {
        generator.generate().encode(packets);
      }
    }
    return output.toByteArray();
  }

  /** RFC 4880 cleartext signatures omit trailing whitespace and the final line ending. */
  private static void updateCleartextSignature(
      PGPSignatureGenerator generator, byte[] cleartext) {
    int offset = 0;
    boolean firstLine = true;
    while (offset < cleartext.length) {
      int end = offset;
      while (end < cleartext.length && cleartext[end] != '\r' && cleartext[end] != '\n') end++;
      if (!firstLine) {
        generator.update((byte) '\r');
        generator.update((byte) '\n');
      }
      int contentEnd = end;
      while (contentEnd > offset
          && (cleartext[contentEnd - 1] == ' ' || cleartext[contentEnd - 1] == '\t')) {
        contentEnd--;
      }
      if (contentEnd > offset) generator.update(cleartext, offset, contentEnd - offset);
      firstLine = false;
      if (end == cleartext.length) break;
      if (cleartext[end] == '\r' && end + 1 < cleartext.length && cleartext[end + 1] == '\n') {
        offset = end + 2;
      } else {
        offset = end + 1;
      }
    }
  }

  private static PGPSignatureGenerator generator(
      Key key, int signatureType, Instant createdAt) throws Exception {
    Provider provider = RepositoryCryptoProvider.current();
    JcaPGPContentSignerBuilder builder = new JcaPGPContentSignerBuilder(
        key.publicKey().getAlgorithm(), HashAlgorithmTags.SHA256);
    if (provider != null) builder.setProvider(provider);
    PGPSignatureGenerator generator = new PGPSignatureGenerator(builder);
    generator.init(signatureType, key.privateKey());
    PGPSignatureSubpacketGenerator packets = new PGPSignatureSubpacketGenerator();
    packets.setSignatureCreationTime(false, Date.from(createdAt));
    generator.setHashedSubpackets(packets.generate());
    return generator;
  }

  public static ParsedKey parse(String privateArmor, String passphrase) {
    try {
      var rings = rings(privateArmor);
      PGPPublicKey signing = signingKey(rings, passphrase).publicKey();
      ByteArrayOutputStream publicBytes = new ByteArrayOutputStream();
      try (ArmoredOutputStream armor = new ArmoredOutputStream(publicBytes)) {
        for (PGPSecretKeyRing ring : rings) ring.toCertificate().encode(armor);
      }
      return new ParsedKey(
          OpenPgpKeyIds.format(signing.getKeyID()),
          HexFormat.of().withUpperCase().formatHex(signing.getFingerprint()),
          publicBytes.toString(java.nio.charset.StandardCharsets.UTF_8));
    } catch (IllegalArgumentException error) {
      throw error;
    } catch (Exception error) {
      throw new IllegalArgumentException("Invalid OpenPGP private key", error);
    }
  }

  private static void requireUsableAt(PGPPublicKey key, Instant instant) {
    Instant createdAt = key.getCreationTime().toInstant();
    if (createdAt.isAfter(instant.plusSeconds(300))) {
      throw new IllegalArgumentException("OpenPGP signing key creation time is in the future");
    }
    long validSeconds = key.getValidSeconds();
    if (validSeconds > 0 && !instant.isBefore(createdAt.plusSeconds(validSeconds))) {
      throw new IllegalArgumentException("OpenPGP signing key is expired");
    }
    if (key.isRevoked()) throw new IllegalArgumentException("OpenPGP signing key is revoked");
  }

  private record Key(PGPPublicKey publicKey, PGPPrivateKey privateKey) { }

  public record ParsedKey(String keyId, String fingerprint, String publicArmor) { }
}
