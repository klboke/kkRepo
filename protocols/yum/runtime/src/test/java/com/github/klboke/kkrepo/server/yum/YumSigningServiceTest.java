package com.github.klboke.kkrepo.server.yum;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.security.EncryptionSecrets;
import com.github.klboke.kkrepo.core.security.SecretCipher;
import com.github.klboke.kkrepo.core.security.TerraformSigningKeyMaterial;
import com.github.klboke.kkrepo.persistence.jdbc.api.YumSigningKeyDao;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.signing.RepositoryCryptoProvider;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import org.bouncycastle.bcpg.ArmoredOutputStream;
import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPSecretKey;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureList;
import org.bouncycastle.openpgp.PGPUtil;
import org.bouncycastle.openpgp.jcajce.JcaPGPObjectFactory;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentSignerBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentVerifierBuilderProvider;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPDigestCalculatorProviderBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPKeyPair;
import org.junit.jupiter.api.Test;

class YumSigningServiceTest {
  private final YumSigningKeyDao keys = mock(YumSigningKeyDao.class);
  private final YumSigningService signing = new YumSigningService(keys);
  private static final String XML = "<repomd xmlns=\"http://linux.duke.edu/metadata/repo\"><revision>1</revision></repomd>";

  @Test
  void cachesOnlyDetachedSignaturesForTheCurrentKeyAndExactBytes() throws Exception {
    assertTrue(signing.signature(7, false, () -> fail("must not fetch unsigned metadata")).isEmpty());
    assertThrows(IllegalArgumentException.class, () -> signing.importKey(7, "bad", null));
    PGPPublicKey first = importKey(1);
    byte[] original = signature(XML);
    assertTrue(verifySignature(first, XML, original));
    assertArrayEquals(original, signature(XML));
    var head = signing.signature(7, true, () -> xml(XML)).orElseThrow();
    assertFalse(head.hasBody());
    assertEquals(original.length, head.contentLength());
    String next = XML.replace(">1<", ">2<");
    assertFalse(verifySignature(first, next, original));
    assertTrue(verifySignature(first, next, signature(next)));
    PGPPublicKey second = importKey(2);
    assertTrue(verifySignature(second, XML, signature(XML)));
  }

  @Test
  void rejectsMalformedTruncatedOrOversizedMetadataBeforeSigning() {
    when(keys.find(7)).thenReturn(Optional.of(new YumSigningKeyDao.Key(1, "A", "unused")));
    for (String content : List.of("<html/>", "<repomd/>", "<repomd", "<!DOCTYPE repomd>" + XML, "")) {
      assertThrows(RepositoryExceptions.BadUpstreamException.class, () -> signature(content));
    }
    for (long length : List.of(10L, 5_000_000L)) {
      assertThrows(RepositoryExceptions.BadUpstreamException.class, () -> signing.signature(7, false,
          () -> RepositoryResponse.ok(new ByteArrayInputStream(new byte[5]), length, "application/xml", null, null)));
    }
  }

  @Test
  void closesInterruptedMetadataAndFailsWhenKeyMaterialCannotBeRead() throws Exception {
    when(keys.find(7)).thenReturn(Optional.of(new YumSigningKeyDao.Key(1, "A", "unused")));
    var stream = mock(InputStream.class);
    when(stream.readNBytes(anyInt())).thenThrow(new IOException("interrupted"));
    assertThrows(RepositoryExceptions.BadUpstreamException.class, () -> signing.signature(7, false,
        () -> RepositoryResponse.ok(stream, -1, "application/xml", null, null)));
    verify(stream).close();
    String invalid = new SecretCipher(EncryptionSecrets.credentialSecret())
        .encrypt(TerraformSigningKeyMaterial.encode("invalid", ""));
    when(keys.find(7)).thenReturn(Optional.of(new YumSigningKeyDao.Key(2, "A", invalid)));
    var error = assertThrows(IllegalStateException.class, () -> signature(XML));
    assertEquals("Failed to sign Yum repository metadata", error.getMessage());
  }

  private PGPPublicKey importKey(long revision) throws Exception {
    var rsa = KeyPairGenerator.getInstance("RSA");
    rsa.initialize(2048);
    var pair = new JcaPGPKeyPair(PGPPublicKey.RSA_SIGN, rsa.generateKeyPair(), new Date());
    var digest = new JcaPGPDigestCalculatorProviderBuilder().build().get(HashAlgorithmTags.SHA1);
    var secret = new PGPSecretKey(PGPSignature.POSITIVE_CERTIFICATION, pair, "Fixture <yum@example.invalid>",
        digest, null, null, new JcaPGPContentSignerBuilder(PGPPublicKey.RSA_SIGN, HashAlgorithmTags.SHA256), null);
    var out = new ByteArrayOutputStream();
    try (var armor = new ArmoredOutputStream(out)) {
      secret.encode(armor);
    }
    doAnswer(call -> {
      String ciphertext = call.getArgument(2);
      assertFalse(ciphertext.contains("PRIVATE KEY"));
      when(keys.find(7)).thenReturn(Optional.of(new YumSigningKeyDao.Key(revision, call.getArgument(1), ciphertext)));
      return null;
    }).when(keys).save(eq(7L), anyString(), anyString());
    signing.importKey(7, out.toString(StandardCharsets.US_ASCII), null);
    return pair.getPublicKey();
  }

  private byte[] signature(String content) throws Exception {
    var response = signing.signature(7, false, () -> xml(content)).orElseThrow();
    assertEquals("application/pgp-signature", response.contentType());
    try (var in = response.body()) {
      return in.readAllBytes();
    }
  }

  private static RepositoryResponse xml(String text) {
    return RepositoryResponse.bytes(200, text.getBytes(StandardCharsets.UTF_8), "application/xml", null, null, false);
  }

  private static boolean verifySignature(PGPPublicKey key, String text, byte[] bytes) throws Exception {
    var objects = new JcaPGPObjectFactory(PGPUtil.getDecoderStream(new ByteArrayInputStream(bytes)));
    var signature = ((PGPSignatureList) objects.nextObject()).get(0);
    signature.init(new JcaPGPContentVerifierBuilderProvider().setProvider(RepositoryCryptoProvider.current()), key);
    signature.update(text.getBytes(StandardCharsets.UTF_8));
    return signature.verify();
  }
}
