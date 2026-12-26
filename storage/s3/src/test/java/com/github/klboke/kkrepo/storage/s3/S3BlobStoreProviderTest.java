package com.github.klboke.kkrepo.storage.s3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.core.blobstore.BlobStoreDescriptor;
import com.github.klboke.kkrepo.storage.s3.config.S3StorageProperties;
import java.util.Map;
import org.junit.jupiter.api.Test;

class S3BlobStoreProviderTest {

  @Test
  void aNodeWithoutTheS3FactoryRefusesToBuildStorage() {
    S3BlobStoreProvider provider = new S3BlobStoreProvider(null, new S3StorageProperties());

    IllegalStateException error = assertThrows(IllegalStateException.class,
        () -> provider.create(descriptor(Map.of())));

    assertTrue(error.getMessage().contains("S3"), error.getMessage());
  }

  @Test
  void explicitRolesNeverInheritNodeKeysAndChangingIdentityReplacesTheClientKey() {
    var defaults = new S3StorageProperties();
    defaults.setAccessKey("node-key");
    defaults.setSecretKey("node-secret");
    var provider = new S3BlobStoreProvider(null, defaults);
    var ecs = descriptor(Map.of("engine", "oss-native", "credentialSource", "ecs-ram-role"));
    var oidc = descriptor(Map.of("engine", "oss-native", "credentialSource", "oidc-role-arn"));
    assertEquals("", provider.configFor(ecs).accessKey());
    assertEquals("", provider.configFor(oidc).secretKey());
    assertEquals(S3CredentialSource.ECS_RAM_ROLE, provider.configFor(ecs).credentialSource());
    assertEquals(S3CredentialSource.OIDC_ROLE_ARN, provider.configFor(oidc).credentialSource());
    assertNotEquals(provider.signature(ecs), provider.signature(oidc));
    assertEquals("node-key", provider.configFor(descriptor(Map.of("engine", "oss-native"))).accessKey());
    assertThrows(IllegalArgumentException.class, () -> provider.configFor(descriptor(Map.of(
        "engine", "oss-native", "credentialSource", "static", "accessKey", "", "secretKey", ""))));
  }

  @Test
  void rowValuesOverrideTheNodeDefaults() {
    S3StorageProperties defaults = new S3StorageProperties();
    defaults.setRegion("us-east-1");
    S3BlobStoreProvider provider = new S3BlobStoreProvider(null, defaults);

    S3BlobStoreConfig config = provider.configFor(descriptor(Map.of("multipartConcurrency", "6")));

    assertEquals("eu-central-1", config.region());
    assertEquals("bucket", config.bucket());
    assertEquals(6, config.multipartConcurrency());
  }

  private static BlobStoreDescriptor descriptor(Map<String, Object> attributes) {
    return new BlobStoreDescriptor(
        1, "s3-store", "s3", "http://127.0.0.1:9000", "eu-central-1", "bucket", "", attributes);
  }
}
