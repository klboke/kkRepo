package com.github.klboke.kkrepo.server.kkguard.dependencytrack;

import com.fasterxml.jackson.core.JsonProcessingException;
import java.io.IOException;

/** Sanitized failure raised when Dependency-Track cannot serve a kkGuard request. */
public class DependencyTrackException extends RuntimeException {
  private final int statusCode;

  public DependencyTrackException(String message) {
    this(message, 0, null);
  }

  public DependencyTrackException(String message, Throwable cause) {
    this(message, 0, cause);
  }

  public DependencyTrackException(String message, int statusCode) {
    this(message, statusCode, null);
  }

  public DependencyTrackException(String message, int statusCode, Throwable cause) {
    super(message, cause);
    this.statusCode = statusCode;
  }

  /** HTTP status returned by Dependency-Track, or {@code 0} when the call never completed. */
  public int statusCode() {
    return statusCode;
  }

  /**
   * Whether the same call may succeed later: the connection failed or was interrupted, or the
   * server answered with a timeout, throttling or 5xx status. Rejected requests, unexpected
   * payloads and configuration errors are permanent.
   */
  public boolean isTransient() {
    if (statusCode != 0) {
      return statusCode == 408 || statusCode == 429 || statusCode >= 500;
    }
    return getCause() instanceof InterruptedException
        || (getCause() instanceof IOException && !(getCause() instanceof JsonProcessingException));
  }
}
