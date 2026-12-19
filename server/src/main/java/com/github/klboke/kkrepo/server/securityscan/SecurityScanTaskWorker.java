package com.github.klboke.kkrepo.server.securityscan;

import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanTask;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.security.scan.ScannerContract.Adapter;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanExecutor.SupersededSecurityScanTaskException;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanFinalizer.LostSecurityScanLeaseException;
import jakarta.annotation.PreDestroy;
import java.net.InetAddress;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Executes claimed tasks concurrently while DB leases remain the cluster ownership authority. */
@Component
public class SecurityScanTaskWorker {
  private static final Logger log = LoggerFactory.getLogger(SecurityScanTaskWorker.class);
  private static final long SHUTDOWN_GRACE_SECONDS = 10;

  private final SecurityScanDao scans;
  private final SecurityScanTaskCoordinator coordinator;
  private final SecurityScanExecutor executor;
  private final SecurityScanFinalizer finalizer;
  private final SecurityScanningProperties properties;
  private final SecurityScanResponseMemoryBudget responseMemoryBudget;
  private final AssetDao assets;
  private final SecurityScanMetrics metrics;
  private final Adapter adapter;
  private final String workerId;
  private final ExecutorService taskExecutor;
  private final List<Future<?>> inFlight = new ArrayList<>();
  private final ScheduledExecutorService heartbeatExecutor;

  public SecurityScanTaskWorker(
      SecurityScanDao scans,
      SecurityScanTaskCoordinator coordinator,
      SecurityScanExecutor executor,
      SecurityScanFinalizer finalizer,
      SecurityScanningProperties properties,
      SecurityScanResponseMemoryBudget responseMemoryBudget,
      AssetDao assets,
      SecurityScanMetrics metrics,
      Adapter adapter) {
    this.scans = scans;
    this.coordinator = coordinator;
    this.executor = executor;
    this.finalizer = finalizer;
    this.properties = properties;
    this.responseMemoryBudget = responseMemoryBudget;
    this.assets = assets;
    this.metrics = metrics;
    this.adapter = adapter;
    this.workerId = hostName() + "-" + UUID.randomUUID();
    this.taskExecutor =
        Executors.newFixedThreadPool(
            Math.max(1, responseMemoryBudget.maxConcurrentTasks()), Thread.ofVirtual().factory());
    this.heartbeatExecutor =
        Executors.newScheduledThreadPool(
            Math.min(2, properties.getWorker().getBatchSize()), Thread.ofVirtual().factory());
  }

  @Scheduled(
      fixedDelayString = "${kkrepo.security-scanning.task-delay-ms:1000}",
      initialDelayString = "${kkrepo.security-scanning.initial-delay-ms:5000}")
  public synchronized void runOnce() {
    if (!properties.isEnabled() || taskExecutor.isShutdown()) {
      return;
    }
    int slots = availableSlots();
    if (slots == 0) return;
    reapExpiredExhaustedTasks();
    List<ScanTask> tasks;
    try {
      tasks = coordinator.claim(workerId, slots);
    } catch (RuntimeException e) {
      log.warn("Failed claiming security scan tasks", e);
      return;
    }
    for (ScanTask task : tasks) {
      inFlight.add(taskExecutor.submit(() -> executeOne(task)));
    }
  }

  synchronized int availableSlots() {
    inFlight.removeIf(future -> {
      if (!future.isDone()) return false;
      if (future.state() == Future.State.FAILED) {
        log.warn("Security scan worker execution escaped its task boundary", future.exceptionNow());
      }
      return true;
    });
    return responseMemoryBudget.maxConcurrentTasks() - inFlight.size();
  }

  private void reapExpiredExhaustedTasks() {
    List<ScanTask> exhausted;
    try {
      exhausted = coordinator.claimExpiredExhausted(workerId);
    } catch (RuntimeException e) {
      log.warn("Failed claiming exhausted security scan tasks", e);
      return;
    }
    for (ScanTask task : exhausted) {
      try {
        finalizer.failCurrentTask(
            task,
            "SCAN_ATTEMPTS_EXHAUSTED",
            "The worker lease expired after the final permitted scan attempt",
            false,
            Instant.now());
      } catch (LostSecurityScanLeaseException e) {
        log.debug("Did not reap exhausted scan task after lease loss: {}", task.id());
      } catch (RuntimeException e) {
        log.warn("Failed terminalizing exhausted security scan task: {}", task.id(), e);
      }
    }
  }

  private void executeOne(ScanTask task) {
    Timer.Sample timer = metrics.start();
    String format = task.assetId() == null
        ? "unknown"
        : assets.findAssetById(task.assetId())
            .map(asset -> asset.format().name())
            .orElse("unknown");
    String outcome = "success";
    int heartbeatSeconds = Math.min(
        properties.getWorker().getHeartbeatSeconds(),
        Math.max(5, properties.getWorker().getLeaseSeconds() / 3));
    Thread activeThread = Thread.currentThread();
    AtomicBoolean finished = new AtomicBoolean();
    Object heartbeatGate = new Object();
    ScheduledFuture<?> heartbeat = heartbeatExecutor.scheduleAtFixedRate(
        () -> heartbeat(task, activeThread, finished, heartbeatGate),
        heartbeatSeconds,
        heartbeatSeconds,
        TimeUnit.SECONDS);
    try {
      try (var ignored = responseMemoryBudget.acquire()) {
        executor.execute(task);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      outcome = retryInterruptedTask(task, finished, heartbeat, heartbeatGate);
    } catch (SupersededSecurityScanTaskException e) {
      outcome = "superseded";
      if (!finalizer.cancelCurrentTask(task, Instant.now())) {
        log.debug("Ignored superseded scan task after lease loss: {}", task.id());
      }
    } catch (LostSecurityScanLeaseException e) {
      outcome = "lease_lost";
      log.debug("Security scan task {} was taken over by another worker", task.id());
    } catch (ScannerCapacityException e) {
      // The adapter confirmed rejection, even if shutdown interrupted the worker afterward.
      boolean restoreInterrupt = stopHeartbeatAndClearInterrupt(finished, heartbeat, heartbeatGate);
      outcome = "defer_error";
      try {
        outcome = deferForCapacity(task, e);
      } finally {
        if (restoreInterrupt) Thread.currentThread().interrupt();
      }
    } catch (ScannerAdapterException e) {
      if (Thread.currentThread().isInterrupted()) {
        outcome = retryInterruptedTask(task, finished, heartbeat, heartbeatGate);
      } else {
        outcome = e.retryable() && task.attempts() < task.maxAttempts() ? "retry" : "failed";
        fail(task, e.code(), e.getMessage(), e.retryable());
      }
    } catch (RuntimeException e) {
      if (Thread.currentThread().isInterrupted()) {
        outcome = retryInterruptedTask(task, finished, heartbeat, heartbeatGate);
      } else {
        outcome = task.attempts() < task.maxAttempts() ? "retry" : "failed";
        log.warn("Unexpected security scan task failure: {}", task.id(), e);
        fail(task, "SCAN_INTERNAL_ERROR", safeMessage(e), true);
      }
    } finally {
      stopHeartbeat(finished, heartbeat, heartbeatGate);
      metrics.recordTask(
          format, task.stage(), task.requestReason(), outcome, timer);
    }
  }

  /**
   * Releases durable work for retry and cancels remote work while temporarily clearing the
   * interrupt flag.
   *
   * <p>HttpClient and the adapter cancellation broadcast abort immediately on an interrupted
   * caller. Stop the task heartbeat first so lease-loss handling cannot re-interrupt this cleanup.
   * Clearing only around cleanup lets shutdown actively stop Syft/Grype and requeue the durable
   * task instead of leaving it RUNNING until lease expiry. An interruption on the final permitted
   * attempt follows the ordinary terminal failure policy. The worker's interruption contract is
   * restored before it returns to the executor.
   */
  private String retryInterruptedTask(
      ScanTask task,
      AtomicBoolean finished,
      ScheduledFuture<?> heartbeat,
      Object heartbeatGate) {
    boolean restoreInterrupt;
    restoreInterrupt = stopHeartbeatAndClearInterrupt(finished, heartbeat, heartbeatGate);
    boolean retryable = task.attempts() < task.maxAttempts();
    String outcome = retryable ? "retry" : "failed";
    try {
      // Keep the fenced RUNNING lease while broadcasting cancellation so another replica cannot
      // claim the same task and then receive this old execution's cancellation request.
      cancelAdapterRun(task);
      try {
        finalizer.failCurrentTask(
            task,
            "SCAN_INTERRUPTED",
            retryable
                ? "Scan execution was interrupted and will retry on an available worker"
                : "Scan execution was interrupted on its final permitted attempt",
            true,
            Instant.now().plusSeconds(backoffSeconds(task.attempts())));
      } catch (LostSecurityScanLeaseException e) {
        outcome = "lease_lost";
        log.debug("Did not requeue interrupted scan task after lease loss: {}", task.id());
      } catch (RuntimeException e) {
        log.warn("Unable to requeue interrupted scan task {}", task.id(), e);
      }
    } finally {
      if (restoreInterrupt) Thread.currentThread().interrupt();
    }
    return outcome;
  }

  private void heartbeat(
      ScanTask task, Thread activeThread, AtomicBoolean finished, Object heartbeatGate) {
    try {
      Instant now = Instant.now();
      boolean renewed = scans.heartbeatTask(
          task.id(),
          task.leaseToken(),
          now.plusSeconds(properties.getWorker().getLeaseSeconds()),
          now);
      if (!renewed) {
        log.debug("Security scan heartbeat lost lease for task {}", task.id());
        boolean cancel = false;
        synchronized (heartbeatGate) {
          if (!finished.get()) {
            activeThread.interrupt();
            cancel = true;
          }
        }
        if (cancel) {
          cancelAdapterRun(task);
        }
      }
    } catch (RuntimeException e) {
      // A periodic executor suppresses all later executions after an exception. Keep retrying
      // until the task completes or its fenced final write observes that another worker owns it.
      log.warn("Security scan heartbeat failed for task {}; retrying", task.id(), e);
    }
  }

  private static void stopHeartbeat(
      AtomicBoolean finished, ScheduledFuture<?> heartbeat, Object heartbeatGate) {
    synchronized (heartbeatGate) {
      finished.set(true);
      heartbeat.cancel(false);
    }
  }

  private static boolean stopHeartbeatAndClearInterrupt(
      AtomicBoolean finished, ScheduledFuture<?> heartbeat, Object heartbeatGate) {
    synchronized (heartbeatGate) {
      finished.set(true);
      heartbeat.cancel(false);
      // A lease-loss callback that acquired the same gate first has already delivered its
      // interrupt. Once this flag is cleared, no later callback can pass the finished check.
      return Thread.interrupted();
    }
  }

  private void cancelAdapterRun(ScanTask task) {
    try {
      adapter.cancel(SecurityScanExecutionId.from(task));
    } catch (RuntimeException e) {
      // The durable cancelled/taken-over task row already fences publication. A cancellation
      // broadcast can still fail if the owning adapter is unavailable, so release is best effort.
      log.debug(
          "Unable to cancel active adapter work for task {} attempt {}",
          task.id(),
          task.attempts(),
          e);
    }
  }

  private void fail(ScanTask task, String code, String summary, boolean retryable) {
    try {
      finalizer.failCurrentTask(
          task,
          code,
          summary,
          retryable,
          Instant.now().plusSeconds(backoffSeconds(task.attempts())));
    } catch (LostSecurityScanLeaseException e) {
      log.debug("Did not update failed scan task after lease loss: {}", task.id());
    }
  }

  private String deferForCapacity(ScanTask task, ScannerCapacityException failure) {
    Instant nextAttemptAt = Instant.now().plusSeconds(failure.retryAfterSeconds())
        .plusMillis(ThreadLocalRandom.current().nextLong(1, 1_001));
    try {
      finalizer.deferForCapacity(task, failure, nextAttemptAt);
      return "deferred";
    } catch (LostSecurityScanLeaseException e) {
      log.debug("Did not defer scan task after lease loss: {}", task.id());
      return "lease_lost";
    }
  }

  private long backoffSeconds(int attempts) {
    int exponent = Math.max(0, Math.min(20, attempts - 1));
    long base = Math.min(
        properties.getWorker().getMaxBackoffSeconds(),
        5L << exponent);
    long jitter = ThreadLocalRandom.current().nextLong(Math.max(1, base / 4 + 1));
    return Math.min(properties.getWorker().getMaxBackoffSeconds(), base + jitter);
  }

  @PreDestroy
  synchronized void shutdown() {
    heartbeatExecutor.shutdownNow();
    taskExecutor.shutdownNow();
    try {
      if (!taskExecutor.awaitTermination(SHUTDOWN_GRACE_SECONDS, TimeUnit.SECONDS)) {
        log.warn(
            "Security scan workers did not finish interrupted-task cleanup within {} seconds",
            SHUTDOWN_GRACE_SECONDS);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static String hostName() {
    try {
      return InetAddress.getLocalHost().getHostName();
    } catch (Exception e) {
      return "kkrepo";
    }
  }

  private static String safeMessage(Throwable error) {
    String value = error.getMessage();
    if (value == null || value.isBlank()) return error.getClass().getSimpleName();
    return value.length() <= 512 ? value : value.substring(0, 512);
  }
}
