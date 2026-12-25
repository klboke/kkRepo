package com.github.klboke.kkrepo.storage.s3;

import java.util.Locale;

/** Only OSS roles need an explicit discriminator in storage. Older rows infer the mode from keys. */
public enum S3CredentialSource {
  STATIC("static"),
  DEFAULT("default"),
  ECS_RAM_ROLE("ecs-ram-role"),
  OIDC_ROLE_ARN("oidc-role-arn");

  private final String id;

  S3CredentialSource(String id) {
    this.id = id;
  }

  public String id() {
    return id;
  }

  public boolean isOssRole() {
    return this == ECS_RAM_ROLE || this == OIDC_ROLE_ARN;
  }

  /** An omitted source preserves the original create/update semantics for static and AWS stores. */
  public static S3CredentialSource parse(String value) {
    if (value == null || value.isBlank()) return null;
    return switch (value.trim().toLowerCase(Locale.ROOT)) {
      case "static" -> STATIC;
      case "default" -> DEFAULT;
      case "ecs-ram-role" -> ECS_RAM_ROLE;
      case "oidc-role-arn" -> OIDC_ROLE_ARN;
      default -> throw new IllegalArgumentException("Unknown S3 credentialSource");
    };
  }

  public static S3CredentialSource resolve(
      String engine, S3CredentialSource source, String accessKey, String secretKey) {
    boolean accessMissing = accessKey == null || accessKey.isBlank();
    boolean secretMissing = secretKey == null || secretKey.isBlank();
    if (accessMissing != secretMissing) {
      throw new IllegalArgumentException("accessKey and secretKey must both be provided or both be empty");
    }
    if (source == null) source = accessMissing ? DEFAULT : STATIC;
    boolean oss = Engine.fromValue(engine) == Engine.OSS_NATIVE;
    if ((source == DEFAULT && oss) || (source.isOssRole() && !oss)) {
      throw new IllegalArgumentException("credentialSource " + source.id + " is not supported by " + engine);
    }
    if (source == STATIC && accessMissing) {
      throw new IllegalArgumentException("Static credentials require both accessKey and secretKey");
    }
    if (source != STATIC && !accessMissing) {
      throw new IllegalArgumentException("Remove accessKey and secretKey when selecting " + source.id);
    }
    return source;
  }
}
