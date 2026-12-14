package com.github.klboke.kkrepo.server.runtime;

/** Shared repository failures. Protocol-specific HTTP rendering stays at the web boundary. */
public final class RepositoryExceptions {
  private RepositoryExceptions() {}

  public static class NotFoundException extends RuntimeException {
    public NotFoundException(String message) { super(message); }
  }

  public static class LayoutPolicyViolation extends RuntimeException {
    public LayoutPolicyViolation(String message) { super(message); }
  }

  public static class VersionPolicyViolation extends RuntimeException {
    public VersionPolicyViolation(String message) { super(message); }
  }

  /** A host policy rejection must reach the host exception handler unchanged. */
  public abstract static class ReadDenied extends RuntimeException {
    protected ReadDenied(String message) { super(message); }
  }

  public static class WritePolicyDenied extends RuntimeException {
    public WritePolicyDenied(String message) { super(message); }
  }

  public static class BadRequestException extends RuntimeException {
    public BadRequestException(String message) { super(message); }
    public BadRequestException(String message, Throwable cause) { super(message, cause); }
  }

  public static final class InvalidMultipartFields extends RuntimeException {
    public InvalidMultipartFields(Exception cause) { super(cause); }
  }

  public static class MethodNotAllowed extends RuntimeException {
    public MethodNotAllowed(String message) { super(message); }
  }

  /** Expected upstream authentication rejection, distinct from transport/programming failures. */
  public static class UpstreamUnauthorizedException extends BadUpstreamException {
    public UpstreamUnauthorizedException() { super("Upstream returned 401"); }
  }

  public static class BadUpstreamException extends RuntimeException {
    public BadUpstreamException(String message) { super(message); }
    public BadUpstreamException(String message, Throwable cause) { super(message, cause); }
  }
}
