package com.github.klboke.kkrepo.server.security;

import com.github.klboke.kkrepo.core.http.OutboundTlsTrust;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import javax.net.SocketFactory;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

public final class LdapsSocketFactory {
  private static final ThreadLocal<SocketFactory> CURRENT = new ThreadLocal<>();

  private LdapsSocketFactory() {
  }

  static SocketFactory create(OutboundTlsTrust trust) throws GeneralSecurityException, IOException {
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(clientKeyManagers(), trust.trustManagers(), null);
    return context.getSocketFactory();
  }

  static void use(SocketFactory factory) {
    CURRENT.set(factory);
  }

  static void clear() {
    CURRENT.remove();
  }

  public static SocketFactory getDefault() {
    return CURRENT.get();
  }

  private static KeyManager[] clientKeyManagers() throws GeneralSecurityException, IOException {
    String path = System.getProperty("javax.net.ssl.keyStore", "");
    String type = System.getProperty("javax.net.ssl.keyStoreType", KeyStore.getDefaultType());
    String provider = System.getProperty("javax.net.ssl.keyStoreProvider", "");
    String secret = System.getProperty("javax.net.ssl.keyStorePassword", "");
    boolean token = "PKCS11".equals(type);
    if (token && !"NONE".equals(path)) {
      throw new GeneralSecurityException("javax.net.ssl.keyStore must be NONE for a PKCS11 key store");
    }
    char[] password = secret.isEmpty() ? null : secret.toCharArray();
    KeyStore store = null;
    if (!type.isEmpty()) {
      store = provider.isEmpty() ? KeyStore.getInstance(type) : KeyStore.getInstance(type, provider);
      if (path.isEmpty() || "NONE".equals(path)) {
        store.load(null, password);
      } else {
        try (InputStream input = Files.newInputStream(Path.of(path))) {
          store.load(input, password);
        }
      }
    }
    KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    factory.init(store, token ? null : password);
    return factory.getKeyManagers();
  }
}
