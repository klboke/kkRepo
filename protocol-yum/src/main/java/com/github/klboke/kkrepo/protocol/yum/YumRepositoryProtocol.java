package com.github.klboke.kkrepo.protocol.yum;

import com.github.klboke.kkrepo.core.ProtocolCapability;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryProtocol;

public final class YumRepositoryProtocol implements RepositoryProtocol {
  /** Persisted per asset binding, even when generated and uploaded content share a blob. */
  public static final String GENERATED_METADATA_ATTRIBUTE = "yumGeneratedMetadata";

  @Override
  public RepositoryFormat format() {
    return RepositoryFormat.YUM;
  }

  @Override
  public ProtocolCapability capability() {
    return new ProtocolCapability(true, true, true, true, true);
  }
}
