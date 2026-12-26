package com.github.klboke.kkrepo.plugin.loader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.kkrepo.builtin.TestBuiltinPlugin;
import com.example.kkrepo.builtin.TestShadowPlugin;
import com.example.kkrepo.test.TestDuplicateBuiltinPlugin;
import com.example.kkrepo.test.TestMismatchedBuiltinPlugin;
import com.example.kkrepo.test.TestNullDescriptorPlugin;
import com.example.kkrepo.test.TestRejectingPlugin;
import com.example.kkrepo.test.TestSignedPlugin;
import com.example.kkrepo.test.TestThrowingPlugin;
import com.example.kkrepo.test.TestBlobStorePlugin;
import com.github.klboke.kkrepo.core.blobstore.BlobStoreProvider;
import com.github.klboke.kkrepo.plugin.api.KkRepoPlugin;
import com.github.klboke.kkrepo.plugin.api.PluginException;
import java.io.InputStream;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PluginLoaderTest {
  private static final String PASSWORD = "changeit";
  private static final String CLASS_ENTRY =
      TestSignedPlugin.class.getName().replace('.', '/') + ".class";
  private static final String SERVICE_ENTRY =
      "META-INF/services/" + KkRepoPlugin.class.getName();

  @Test
  void loadsSignedPlugin(@TempDir Path temp) throws Exception {
    Fixture fixture = fixture(temp);
    Path jar = fixture.plugins().resolve("test-plugin.jar");
    createJar(jar, "1.0", true, fixture.keystore());

    PluginLoader loader = new PluginLoader(
        fixture.plugins(), fixture.truststore(), PASSWORD.toCharArray());
    try (LoadedPlugins loaded = loader.load()) {
      assertEquals(1, loaded.plugins().size());
      assertEquals(1, loaded.remoteTransports().size());
      assertEquals("test-signed", loaded.remoteTransports().getFirst().type());
      assertEquals(1, loaded.repositoryFormats().size());
      assertEquals("test-format", loaded.repositoryFormats().getFirst().id().value());
      assertEquals(1, loaded.repositoryProtocolHandlers().size());
    }
  }

  @Test
  void rejectsUnsignedPlugin(@TempDir Path temp) throws Exception {
    Fixture fixture = fixture(temp);
    Path jar = fixture.plugins().resolve("unsigned.jar");
    createJar(jar, "1.0", false, null);

    PluginLoader loader = new PluginLoader(
        fixture.plugins(), fixture.truststore(), PASSWORD.toCharArray());
    assertThrows(PluginException.class, loader::load);
    assertThrows(PluginException.class,
        () -> new SignedJarVerifier(fixture.truststore(), PASSWORD.toCharArray()).verify(jar));
  }

  @Test
  void rejectsSignedJarWithoutCodeEntries(@TempDir Path temp) throws Exception {
    Fixture fixture = fixture(temp);
    Path jar = temp.resolve("empty.jar");
    createJar(jar, true, fixture.keystore(), Map.of());

    assertThrows(PluginException.class,
        () -> new SignedJarVerifier(fixture.truststore(), PASSWORD.toCharArray()).verify(jar));
  }

  @Test
  void rejectsPluginSignedByAnotherKey(@TempDir Path temp) throws Exception {
    Fixture fixture = fixture(temp);
    Path otherKeystore = fixture.keys().resolve("other.p12");
    generateKeyPair(otherKeystore, "plugin");
    Path jar = fixture.plugins().resolve("wrong-signer.jar");
    createJar(jar, "1.0", true, otherKeystore);

    PluginLoader loader = new PluginLoader(
        fixture.plugins(), fixture.truststore(), PASSWORD.toCharArray());
    assertThrows(PluginException.class, loader::load);
    assertThrows(PluginException.class,
        () -> new SignedJarVerifier(fixture.truststore(), PASSWORD.toCharArray()).verify(jar));
  }

  @Test
  void rejectsTamperedPlugin(@TempDir Path temp) throws Exception {
    Fixture fixture = fixture(temp);
    Path signed = temp.resolve("signed.jar");
    createJar(signed, "1.0", true, fixture.keystore());
    Path tampered = fixture.plugins().resolve("tampered.jar");
    tamper(signed, tampered);

    PluginLoader loader = new PluginLoader(
        fixture.plugins(), fixture.truststore(), PASSWORD.toCharArray());
    assertThrows(PluginException.class, loader::load);
    assertThrows(PluginException.class,
        () -> new SignedJarVerifier(fixture.truststore(), PASSWORD.toCharArray()).verify(tampered));
  }

  @Test
  void rejectsSignedPluginJarsDeclaringAManifestClassPath(@TempDir Path temp) throws Exception {
    Fixture fixture = fixture(temp);
    // The signature of the entry JAR is valid; it cannot vouch for the dependency it names.
    createJar(fixture.plugins().resolve("class-path.jar"), true, fixture.keystore(),
        pluginEntries(TestSignedPlugin.class, descriptor("1.0")),
        Map.of(Attributes.Name.CLASS_PATH, "lib/dependency.jar"));

    PluginException error = assertThrows(PluginException.class, loader(fixture)::load);

    assertTrue(error.getMessage().contains("manifest Class-Path"), error.getMessage());
  }

  @Test
  void acceptsSignedPluginJarsWithABlankManifestClassPath(@TempDir Path temp) throws Exception {
    Fixture fixture = fixture(temp);
    createJar(fixture.plugins().resolve("blank-class-path.jar"), true, fixture.keystore(),
        pluginEntries(TestSignedPlugin.class, descriptor("1.0")),
        Map.of(Attributes.Name.CLASS_PATH, " "));

    try (LoadedPlugins loaded = loader(fixture).load()) {
      assertEquals(1, loaded.plugins().size());
    }
  }

  @Test
  void loadsSharedCoreTypesFromTheHostEvenWhenThePluginJarCopiesThem(@TempDir Path temp)
      throws Exception {
    Fixture fixture = fixture(temp);
    Map<String, byte[]> entries = new HashMap<>(pluginEntries(TestBlobStorePlugin.class,
        descriptor("1.0", TestBlobStorePlugin.class.getName())));
    entries.put(BlobStoreProvider.class.getName().replace('.', '/') + ".class",
        classBytes(BlobStoreProvider.class));
    createJar(fixture.plugins().resolve("shaded-core.jar"), true, fixture.keystore(), entries);

    try (LoadedPlugins loaded = loader(fixture).load()) {
      BlobStoreProvider provider = loaded.blobStoreProviders().getFirst();
      assertEquals("test-blob", provider.type());
      ClassLoader plugin = provider.getClass().getClassLoader();
      assertSame(loaded.classLoaders().getFirst(), plugin);
      assertSame(BlobStoreProvider.class, plugin.loadClass(BlobStoreProvider.class.getName()));
    }
  }

  @Test
  void rejectsIncompatibleApiVersion(@TempDir Path temp) throws Exception {
    Fixture fixture = fixture(temp);
    Path jar = fixture.plugins().resolve("future-api.jar");
    createJar(jar, "2.0", true, fixture.keystore());

    PluginLoader loader = new PluginLoader(
        fixture.plugins(), fixture.truststore(), PASSWORD.toCharArray());
    assertThrows(PluginException.class, loader::load);
  }

  @Test
  void discoversBuiltInPluginsThroughTheServiceLoader(@TempDir Path temp) throws Exception {
    try (URLClassLoader builtins = builtins(temp, TestBuiltinPlugin.class);
        LoadedPlugins loaded = PluginLoader.loadBuiltins(builtins)) {
      assertEquals(List.of("test-builtin"),
          loaded.plugins().stream().map(plugin -> plugin.descriptor().id()).toList());
      assertEquals("test-builtin", loaded.repositoryFormats().getFirst().id().value());
      assertEquals(1, loaded.repositoryProtocolHandlers().size());
      assertTrue(loaded.classLoaders().isEmpty());
    }
  }

  @Test
  void rejectsABuiltInRouteClaimedTwiceWhateverTheOrder(@TempDir Path temp) throws Exception {
    try (URLClassLoader builtins = builtins(temp, TestBuiltinPlugin.class, TestShadowPlugin.class)) {
      PluginException error = assertThrows(PluginException.class, () -> PluginLoader.loadBuiltins(builtins));
      assertTrue(error.getMessage().contains("Duplicate repository protocol route test-builtin/HOSTED GET **"),
          error.getMessage());
    }
  }

  @Test
  void loadsBuiltInsFirstThenSignedPluginsInOneRegistry(@TempDir Path temp) throws Exception {
    Fixture fixture = fixture(temp);
    createJar(fixture.plugins().resolve("test-plugin.jar"), "1.0", true, fixture.keystore());
    PluginLoader loader = new PluginLoader(
        fixture.plugins(), fixture.truststore(), PASSWORD.toCharArray());

    try (URLClassLoader builtins = builtins(temp, TestBuiltinPlugin.class);
        LoadedPlugins loaded = loader.load(builtins)) {
      assertEquals(List.of("test-builtin", "test-signed"),
          loaded.plugins().stream().map(plugin -> plugin.descriptor().id()).toList());
      assertEquals(2, loaded.repositoryFormats().size());
      assertEquals(1, loaded.classLoaders().size());
    }
  }

  @Test
  void aSignedPluginCannotReplaceARouteOwnedByABuiltIn(@TempDir Path temp) throws Exception {
    Fixture fixture = fixture(temp);
    createJar(fixture.plugins().resolve("test-plugin.jar"), "1.0", true, fixture.keystore());
    PluginLoader loader = new PluginLoader(
        fixture.plugins(), fixture.truststore(), PASSWORD.toCharArray());

    try (URLClassLoader builtins = builtins(temp, TestShadowPlugin.class)) {
      PluginException error = assertThrows(PluginException.class, () -> loader.load(builtins));
      assertTrue(error.getMessage().contains("test-signed")
          && error.getMessage().contains("Duplicate repository protocol route test-format/HOSTED GET **"),
          error.getMessage());
    }
  }

  @Test
  void loadsNothingFromAMissingPluginDirectory(@TempDir Path temp) throws Exception {
    Fixture fixture = fixture(temp);
    PluginLoader loader = new PluginLoader(
        temp.resolve("missing"), fixture.truststore(), PASSWORD.toCharArray());

    try (LoadedPlugins loaded = loader.load()) {
      assertTrue(loaded.plugins().isEmpty());
    }
  }

  @Test
  void rejectsJarWithoutDescriptor(@TempDir Path temp) throws Exception {
    Fixture fixture = fixture(temp);
    Path jar = fixture.plugins().resolve("missing-descriptor.jar");
    createJar(jar, true, fixture.keystore(), Map.of(
        CLASS_ENTRY, classBytes(TestSignedPlugin.class),
        SERVICE_ENTRY, service(TestSignedPlugin.class)));

    assertThrows(PluginException.class, loader(fixture)::load);
  }

  @Test
  void rejectsInvalidAndEmptyDescriptors(@TempDir Path temp) throws Exception {
    Fixture fixture = fixture(temp);
    Path invalid = fixture.plugins().resolve("invalid.json.jar");
    createJar(invalid, true, fixture.keystore(), Map.of(
        CLASS_ENTRY, classBytes(TestSignedPlugin.class),
        SERVICE_ENTRY, service(TestSignedPlugin.class),
        PluginLoader.DESCRIPTOR_PATH, "{".getBytes(StandardCharsets.UTF_8)));
    Path empty = fixture.plugins().resolve("empty.json.jar");
    createJar(empty, true, fixture.keystore(), Map.of(
        CLASS_ENTRY, classBytes(TestSignedPlugin.class),
        SERVICE_ENTRY, service(TestSignedPlugin.class),
        PluginLoader.DESCRIPTOR_PATH, "null".getBytes(StandardCharsets.UTF_8)));

    assertThrows(PluginException.class, loader(fixture)::load);
  }

  @Test
  void rejectsMissingAndParentProvidedMainClasses(@TempDir Path temp) throws Exception {
    Fixture fixture = fixture(temp);
    PluginLoader loader = loader(fixture);
    createJar(fixture.plugins().resolve("a-missing-main.jar"), true, fixture.keystore(),
        pluginEntries(TestSignedPlugin.class,
            descriptor("1.0", "com.example.MissingPlugin")));
    assertThrows(PluginException.class, loader::load);

    Files.delete(fixture.plugins().resolve("a-missing-main.jar"));
    createJar(fixture.plugins().resolve("parent-main.jar"), true, fixture.keystore(), Map.of(
        SERVICE_ENTRY, service(TestBuiltinPlugin.class),
        PluginLoader.DESCRIPTOR_PATH, descriptor("1.0", TestBuiltinPlugin.class.getName())));
    assertThrows(PluginException.class, loader::load);
  }

  @Test
  void rejectsDuplicateExternalPluginIds(@TempDir Path temp) throws Exception {
    Fixture fixture = fixture(temp);
    for (String name : List.of("a.jar", "b.jar")) {
      createJar(fixture.plugins().resolve(name), true, fixture.keystore(),
          pluginEntries(TestSignedPlugin.class,
              descriptor("1.0", TestSignedPlugin.class.getName())));
    }

    assertThrows(PluginException.class, loader(fixture)::load);
  }

  @Test
  void wrapsRuntimeContributionFailuresAndRegistrationRejections(@TempDir Path temp) throws Exception {
    Fixture fixture = fixture(temp);
    PluginLoader loader = loader(fixture);
    createJar(fixture.plugins().resolve("throwing.jar"), true, fixture.keystore(),
        pluginEntries(TestThrowingPlugin.class,
            descriptor("1.0", TestThrowingPlugin.class.getName())));
    PluginException runtime = assertThrows(PluginException.class, loader::load);
    assertTrue(runtime.getMessage().contains("Unable to load plugins"), runtime.getMessage());

    Files.delete(fixture.plugins().resolve("throwing.jar"));
    createJar(fixture.plugins().resolve("rejecting.jar"), true, fixture.keystore(),
        pluginEntries(TestRejectingPlugin.class,
            descriptor("1.0", TestRejectingPlugin.class.getName())));
    PluginException rejected = assertThrows(PluginException.class, loader::load);
    assertTrue(rejected.getMessage().contains("registration rejected"), rejected.getMessage());
  }

  @Test
  void rejectsBuiltInsWithNoDescriptorMismatchedMainClassOrDuplicateId(@TempDir Path temp) throws Exception {
    try (URLClassLoader builtins = builtins(temp, TestNullDescriptorPlugin.class)) {
      assertThrows(PluginException.class, () -> PluginLoader.loadBuiltins(builtins));
    }
    try (URLClassLoader builtins = builtins(temp, TestMismatchedBuiltinPlugin.class)) {
      assertThrows(PluginException.class, () -> PluginLoader.loadBuiltins(builtins));
    }
    try (URLClassLoader builtins =
             builtins(temp, TestBuiltinPlugin.class, TestDuplicateBuiltinPlugin.class)) {
      assertThrows(PluginException.class, () -> PluginLoader.loadBuiltins(builtins));
    }
  }

  @Test
  void rejectsTruststoreWithoutCertificates(@TempDir Path temp) throws Exception {
    Path empty = temp.resolve("empty.p12");
    java.security.KeyStore store = java.security.KeyStore.getInstance("PKCS12");
    store.load(null, PASSWORD.toCharArray());
    try (java.io.OutputStream output = Files.newOutputStream(empty)) {
      store.store(output, PASSWORD.toCharArray());
    }

    assertThrows(PluginException.class,
        () -> new SignedJarVerifier(empty, PASSWORD.toCharArray()));
  }

  /** Class loader exposing {@code plugins} as classpath built-ins through a service descriptor. */
  private static URLClassLoader builtins(Path temp, Class<?>... plugins) throws Exception {
    Path root = Files.createDirectories(temp.resolve("builtins"));
    Path services = Files.createDirectories(root.resolve("META-INF/services"));
    Files.writeString(services.resolve(KkRepoPlugin.class.getName()),
        String.join("\n", java.util.Arrays.stream(plugins).map(Class::getName).toList()) + "\n");
    return new URLClassLoader(new java.net.URL[] {root.toUri().toURL()},
        PluginLoaderTest.class.getClassLoader());
  }

  private static Fixture fixture(Path temp) throws Exception {
    Path plugins = Files.createDirectories(temp.resolve("plugins"));
    Path keys = Files.createDirectories(temp.resolve("keys"));
    Path keystore = keys.resolve("plugin.p12");
    Path truststore = keys.resolve("trust.p12");
    generateKeyPair(keystore, "plugin");
    trust(keystore, "plugin", truststore);
    return new Fixture(plugins, keys, keystore, truststore);
  }

  private static void generateKeyPair(Path keystore, String alias) throws Exception {
    run(tool("keytool"),
        "-genkeypair",
        "-alias", alias,
        "-keyalg", "RSA",
        "-keysize", "2048",
        "-validity", "365",
        "-dname", "CN=Test Plugin",
        "-keystore", keystore.toString(),
        "-storetype", "PKCS12",
        "-storepass", PASSWORD,
        "-keypass", PASSWORD);
  }

  private static void trust(Path keystore, String alias, Path truststore) throws Exception {
    Path certificate = keystore.resolveSibling(alias + ".cer");
    run(tool("keytool"),
        "-exportcert",
        "-alias", alias,
        "-keystore", keystore.toString(),
        "-storepass", PASSWORD,
        "-file", certificate.toString());
    run(tool("keytool"),
        "-importcert",
        "-alias", alias,
        "-file", certificate.toString(),
        "-keystore", truststore.toString(),
        "-storetype", "PKCS12",
        "-storepass", PASSWORD,
        "-noprompt");
  }

  private static PluginLoader loader(Fixture fixture) throws Exception {
    return new PluginLoader(fixture.plugins(), fixture.truststore(), PASSWORD.toCharArray());
  }

  private static void createJar(
      Path jar, String apiVersion, boolean signed, Path keystore) throws Exception {
    createJar(jar, signed, keystore, pluginEntries(TestSignedPlugin.class, descriptor(apiVersion)));
  }

  private static void createJar(
      Path jar, boolean signed, Path keystore, Map<String, byte[]> entries) throws Exception {
    createJar(jar, signed, keystore, entries, Map.of());
  }

  private static void createJar(
      Path jar, boolean signed, Path keystore, Map<String, byte[]> entries,
      Map<Attributes.Name, String> mainAttributes) throws Exception {
    Manifest manifest = new Manifest();
    manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
    mainAttributes.forEach(manifest.getMainAttributes()::put);
    try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
      for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
        add(output, entry.getKey(), entry.getValue());
      }
    }
    if (signed) {
      run(tool("jarsigner"),
          "-keystore", keystore.toString(),
          "-storetype", "PKCS12",
          "-storepass", PASSWORD,
          "-keypass", PASSWORD,
          jar.toString(),
          "plugin");
    }
  }

  private static Map<String, byte[]> pluginEntries(Class<?> type, byte[] descriptor)
      throws Exception {
    return Map.of(
        type.getName().replace('.', '/') + ".class", classBytes(type),
        SERVICE_ENTRY, service(type),
        PluginLoader.DESCRIPTOR_PATH, descriptor);
  }

  private static byte[] service(Class<?> type) {
    return (type.getName() + "\n").getBytes(StandardCharsets.UTF_8);
  }

  private static byte[] descriptor(String apiVersion) {
    return descriptor(apiVersion, TestSignedPlugin.class.getName());
  }

  private static byte[] descriptor(String apiVersion, String mainClass) {
    return """
        {"id":"test-signed","version":"1.0.0","apiVersion":"%s","mainClass":"%s",
         "capabilities":["remote.transport"]}
        """.formatted(apiVersion, mainClass)
        .getBytes(StandardCharsets.UTF_8);
  }

  private static byte[] classBytes(Class<?> type) throws Exception {
    String entry = type.getName().replace('.', '/') + ".class";
    try (InputStream input = type.getClassLoader().getResourceAsStream(entry)) {
      if (input == null) {
        throw new IllegalStateException("Missing test class resource: " + entry);
      }
      return input.readAllBytes();
    }
  }

  private static void add(JarOutputStream output, String name, byte[] bytes) throws Exception {
    output.putNextEntry(new JarEntry(name));
    output.write(bytes);
    output.closeEntry();
  }

  private static void tamper(Path signed, Path outputJar) throws Exception {
    try (JarFile input = new JarFile(signed.toFile());
         JarOutputStream output = new JarOutputStream(Files.newOutputStream(outputJar))) {
      Enumeration<JarEntry> entries = input.entries();
      while (entries.hasMoreElements()) {
        JarEntry entry = entries.nextElement();
        byte[] bytes = input.getInputStream(entry).readAllBytes();
        if (CLASS_ENTRY.equals(entry.getName())) {
          bytes[bytes.length - 1] ^= 0x01;
        }
        output.putNextEntry(new JarEntry(entry.getName()));
        output.write(bytes);
        output.closeEntry();
      }
    }
  }

  private static String tool(String name) {
    boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
    String executable = windows ? name + ".exe" : name;
    return Path.of(System.getProperty("java.home"), "bin", executable).toString();
  }

  private static void run(String... command) throws Exception {
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    int exit = process.waitFor();
    if (exit != 0) {
      throw new IllegalStateException(
          "Command failed (" + exit + "): " + String.join(" ", command) + "\n" + output);
    }
  }

  private record Fixture(
      Path plugins, Path keys, Path keystore, Path truststore) {
  }
}
