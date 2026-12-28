import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.boot.loader.launch.JarLauncher;

/** Local process control for the Windows JVM archive. No network control port or Windows service. */
public final class KkRepoLauncher {
  private final Path launcher;
  private final Path home;
  private final Path conf;
  private final Path logs;
  private final Path pidFile;
  private final Path jar;

  private KkRepoLauncher() throws Exception {
    launcher = Path.of(KkRepoLauncher.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    home = path("KKREPO_HOME", launcher.getParent().getParent());
    conf = path("KKREPO_CONF_DIR", home.resolve("conf"));
    logs = path("KKREPO_LOG_DIR", home.resolve("logs"));
    pidFile = path("KKREPO_PID_FILE", logs.resolve("kkrepo.pid"));
    jar = path("KKREPO_JAR_FILE", home.resolve("lib/kkrepo.jar"));
  }

  private static Path path(String variable, Path fallback) {
    String value = System.getenv(variable);
    return (value == null || value.isBlank() ? fallback : Path.of(value)).toAbsolutePath().normalize();
  }

  public static void main(String[] args) {
    try {
      var launcher = new KkRepoLauncher();
      if (args.length != 1) throw new IllegalArgumentException("Expected start, status, stop or restart");
      if ("serve".equals(args[0])) {
        launcher.serve();
      } else {
        System.exit(launcher.control(args[0]));
      }
    } catch (Exception e) {
      System.err.println("[kkrepo] " + e);
      System.exit(1);
    }
  }

  private int control(String action) throws Exception {
    Files.createDirectories(pidFile.getParent());
    try (var channel = FileChannel.open(Path.of(pidFile + ".lock"), CREATE, WRITE);
         var lock = channel.tryLock()) {
      if (lock == null) throw new IOException("Another launcher command is in progress");
      ProcessHandle running = runningProcess();
      switch (action) {
        case "status" -> {
          if (running == null) {
            System.out.println("[status] stopped");
            return 3;
          }
          System.out.println("[status] running, pid=" + running.pid());
          health();
        }
        case "start" -> {
          if (running == null) start(validateStart());
          else System.out.println("[start] already running, pid=" + running.pid());
        }
        case "stop" -> stop(running);
        case "restart" -> {
          List<String> options = validateStart();
          stop(running);
          start(options);
        }
        default -> throw new IllegalArgumentException("Expected start, status, stop or restart");
      }
      return 0;
    }
  }

  private ProcessHandle runningProcess() throws IOException {
    if (!Files.exists(pidFile)) return null;
    String text = Files.readString(pidFile).trim();
    if (!text.matches("[1-9][0-9]{0,9}")) throw new IOException("Invalid PID file " + pidFile);
    var process = ProcessHandle.of(Long.parseLong(text)).orElse(null);
    if (process == null || !process.isAlive()) return null;
    // A PID reused after this file was written belongs to a different process.
    long written = Files.getLastModifiedTime(pidFile).toMillis();
    if (process.info().startInstant().filter(t -> t.toEpochMilli() > written).isPresent()) return null;
    return process;
  }

  private List<String> validateStart() throws IOException {
    String runtime = System.getenv().getOrDefault("KKREPO_RUNTIME", "auto");
    if (!"auto".equals(runtime) && !"jvm".equals(runtime)) {
      throw new IOException("Windows launchers require KKREPO_RUNTIME=auto or jvm");
    }
    for (Path file : List.of(jar, conf.resolve("application.properties"))) {
      if (!Files.isRegularFile(file)) throw new IOException("Missing file " + file);
    }
    return javaOptions(System.getenv().getOrDefault("JAVA_OPTS", ""));
  }

  // ProcessBuilder expects individual arguments. Group quoted spans but keep Windows
  // path separators literal, including in -Dkey="C:\Program Files\..." values.
  private static List<String> javaOptions(String value) {
    List<String> options = new ArrayList<>();
    StringBuilder argument = new StringBuilder();
    char quote = 0;
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (quote != 0) {
        if (c == quote) quote = 0;
        else argument.append(c);
      } else if (c == '"' || c == '\'') {
        quote = c;
      } else if (!Character.isWhitespace(c)) {
        argument.append(c);
      } else if (!argument.isEmpty()) {
        options.add(argument.toString());
        argument.setLength(0);
      }
    }
    if (quote != 0) throw new IllegalArgumentException("Unclosed quote in JAVA_OPTS");
    if (!argument.isEmpty()) options.add(argument.toString());
    return options;
  }

  private void start(List<String> options) throws Exception {
    Files.createDirectories(home.resolve("data"));
    Files.createDirectories(logs);
    Path console = path("KKREPO_CONSOLE_LOG", logs.resolve("console.log"));
    Files.createDirectories(console.getParent());
    Files.deleteIfExists(pidFile);
    // javaw detaches the server from the caller's Windows console.
    Path javaBin = Path.of(System.getProperty("java.home"), "bin");
    Path java = javaBin.resolve(File.separatorChar == '\\' ? "javaw.exe" : "java");
    if (!Files.isRegularFile(java)) java = javaBin.resolve("java.exe");
    var command = new ArrayList<String>();
    command.add(java.toString());
    command.addAll(options);
    command.addAll(List.of("-cp", launcher + File.pathSeparator + jar, "KkRepoLauncher", "serve"));
    var builder = new ProcessBuilder(command).directory(home.toFile())
        .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(console.toFile()));
    builder.environment().put("KKREPO_HOME", home.toString());
    builder.environment().put("KKREPO_CONF_DIR", conf.toString());
    builder.environment().put("KKREPO_PID_FILE", pidFile.toString());
    Process child = builder.start();
    try {
      Files.writeString(pidFile, Long.toString(child.pid()));
    } catch (IOException e) {
      child.destroy();
      throw e;
    }
    if (child.waitFor(1, TimeUnit.SECONDS)) {
      Files.deleteIfExists(pidFile);
      throw new IOException("Server exited during startup. See " + console);
    }
    System.out.println("[start] pid=" + child.pid() + ", log=" + console);
  }

  private Path stopRequest(ProcessHandle process) {
    long started = process.info().startInstant().orElseThrow().toEpochMilli();
    return Path.of(pidFile + "." + process.pid() + "." + started + ".stop");
  }

  // Windows process termination skips JVM shutdown hooks. Signal only this instance and
  // let Spring drain requests and close its resources before a restart can proceed.
  private void serve() throws Exception {
    Path request = stopRequest(ProcessHandle.current());
    Thread.startVirtualThread(() -> {
      try {
        while (!Files.exists(request)) Thread.sleep(500);
        System.exit(0);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    });
    JarLauncher.main(new String[] {"--spring.config.additional-location=" + conf.toUri()});
  }

  private void stop(ProcessHandle process) throws Exception {
    if (process != null) {
      int timeout = Integer.parseInt(System.getenv().getOrDefault("KKREPO_STOP_TIMEOUT_SECONDS", "30"));
      if (timeout <= 0) throw new IllegalArgumentException("Stop timeout must be positive");
      Path request = stopRequest(process);
      Files.writeString(request, "stop");
      try {
        process.onExit().get(timeout, TimeUnit.SECONDS);
      } catch (TimeoutException e) {
        throw new IOException("Stop timed out. Check the server logs and PID file " + pidFile);
      }
      Files.deleteIfExists(request);
    }
    Files.deleteIfExists(pidFile);
    System.out.println("[stop] stopped");
  }

  private void health() throws IOException {
    Properties config = new Properties();
    Path file = conf.resolve("application.properties");
    if (Files.isRegularFile(file)) {
      try (var input = Files.newInputStream(file)) {
        config.load(input);
      }
    }
    String port = System.getenv().getOrDefault("KKREPO_MANAGEMENT_PORT",
        System.getenv().getOrDefault("MANAGEMENT_SERVER_PORT", config.getProperty("management.server.port", "8081")));
    String url = System.getenv().getOrDefault("KKREPO_HEALTH_URL", "http://127.0.0.1:" + port + "/actuator/health");
    try {
      var connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
      connection.setConnectTimeout(2000);
      connection.setReadTimeout(2000);
      try {
        int code = connection.getResponseCode();
        System.out.println("[status] health=" + (code >= 200 && code < 300 ? "UP" : "UNKNOWN"));
      } finally {
        connection.disconnect();
      }
    } catch (IOException | IllegalArgumentException e) {
      System.out.println("[status] health=UNKNOWN");
    }
  }
}
