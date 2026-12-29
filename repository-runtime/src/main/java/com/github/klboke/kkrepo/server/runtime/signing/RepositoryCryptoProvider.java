package com.github.klboke.kkrepo.server.runtime.signing;

import java.security.Provider;
import java.security.Security;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.springframework.core.NativeDetector;

public final class RepositoryCryptoProvider {
  private RepositoryCryptoProvider() {
  }

  public static Provider current() {
    if (NativeDetector.inNativeImage()) return null;
    Provider provider = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME);
    if (provider == null) {
      Security.addProvider(new BouncyCastleProvider());
      provider = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME);
    }
    if (provider == null) throw new IllegalStateException("Bouncy Castle provider is unavailable");
    return provider;
  }
}
