package com.github.klboke.kkrepo.server.yum;

import com.github.klboke.kkrepo.cache.LocalCache;
import com.github.klboke.kkrepo.cache.LocalCacheFactory;
import com.github.klboke.kkrepo.core.security.EncryptionSecrets;
import com.github.klboke.kkrepo.core.security.SecretCipher;
import com.github.klboke.kkrepo.core.security.TerraformSigningKeyMaterial;
import com.github.klboke.kkrepo.persistence.jdbc.api.YumSigningKeyDao;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.signing.OpenPgpSigner;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.function.Supplier;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import org.springframework.stereotype.Service;

/** Detached OpenPGP signatures over the exact repomd.xml served by the repository. */
@Service
public final class YumSigningService {
  private static final int MAX_REPOMD_BYTES = 4 * 1024 * 1024;
  private final YumSigningKeyDao keys;

  // Only signatures are cached. Each replica checks the current database key and document digest
  // before reuse, so key rotation and metadata changes do not wait for TTL or invalidation events.
  private final LocalCache<SignatureId, byte[]> signatures = LocalCacheFactory.standard()
      .<SignatureId, byte[]>builder("yum-repomd-signatures")
      .maximumSize(512).expireAfterWrite(Duration.ofMinutes(5)).build();

  public YumSigningService(YumSigningKeyDao keys) {
    this.keys = keys;
  }

  public void importKey(long repositoryId, String armor, String passphrase) {
    String password = passphrase == null ? "" : passphrase;
    var parsed = OpenPgpSigner.parse(armor, password);
    keys.save(repositoryId, parsed.fingerprint(), cipher().encrypt(TerraformSigningKeyMaterial.encode(armor, password)));
  }

  Optional<RepositoryResponse> signature(long repositoryId, boolean headOnly, Supplier<RepositoryResponse> metadata) {
    return keys.find(repositoryId).map(key -> {
      byte[] xml = readMetadata(metadata.get());
      SignatureId id = new SignatureId(repositoryId, key.revision(), key.fingerprint(), YumService.sha256(xml));
      byte[] bytes = signatures.get(id, ignored -> sign(xml, key));
      return RepositoryResponse.bytes(200, bytes, "application/pgp-signature", null, null, headOnly);
    });
  }

  private static byte[] readMetadata(RepositoryResponse response) {
    if (response.status() != 200 || !response.hasBody() || response.contentLength() > MAX_REPOMD_BYTES) {
      response.closeBodyIfOpen();
      throw new RepositoryExceptions.BadUpstreamException("Expected a bounded Yum repomd.xml document");
    }
    try (var in = response.body()) {
      byte[] xml = in.readNBytes(MAX_REPOMD_BYTES + 1);
      if (xml.length > MAX_REPOMD_BYTES || (response.contentLength() >= 0 && xml.length != response.contentLength())) {
        throw new RepositoryExceptions.BadUpstreamException("Invalid Yum repomd.xml length");
      }
      return xml;
    } catch (IOException failure) {
      throw new RepositoryExceptions.BadUpstreamException("Cannot read Yum repomd.xml", failure);
    }
  }

  private static byte[] sign(byte[] xml, YumSigningKeyDao.Key key) {
    requireRepomd(xml);
    var material = TerraformSigningKeyMaterial.decode(cipher().decrypt(key.encryptedPrivateKey()));
    try {
      return OpenPgpSigner.open(material.privateKeyArmor(), material.passphrase(), Instant.now()).detached(xml);
    } catch (Exception failure) {
      throw new IllegalStateException("Failed to sign Yum repository metadata", failure);
    }
  }

  private static void requireRepomd(byte[] xml) {
    var factory = XMLInputFactory.newDefaultFactory();
    factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
    factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
    try {
      var reader = factory.createXMLStreamReader(new ByteArrayInputStream(xml));
      try {
        boolean root = false;
        while (reader.hasNext()) {
          int event = reader.next();
          if (event == XMLStreamConstants.DTD) throw new XMLStreamException("Unexpected DTD");
          if (!root && event == XMLStreamConstants.START_ELEMENT) {
            if (!"repomd".equals(reader.getLocalName())
                || !"http://linux.duke.edu/metadata/repo".equals(reader.getNamespaceURI())) {
              throw new XMLStreamException("Unexpected root element");
            }
            root = true;
          }
        }
        if (!root) throw new XMLStreamException("Missing root element");
      } finally {
        reader.close();
      }
    } catch (XMLStreamException invalid) {
      throw new RepositoryExceptions.BadUpstreamException("Invalid Yum repomd.xml");
    }
  }

  private static SecretCipher cipher() {
    return new SecretCipher(EncryptionSecrets.credentialSecret());
  }

  private record SignatureId(long repositoryId, long revision, String fingerprint, String sha256) { }
}
