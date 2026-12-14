package com.github.klboke.kkrepo.core;

/** Persisted asset attributes shared across protocol writers and repository maintenance. */
public final class AssetAttributes {
  /** A user upload and generated metadata can reference the same blob. */
  public static final String YUM_GENERATED_METADATA = "yumGeneratedMetadata";

  private AssetAttributes() {}
}
