package com.github.klboke.kkrepo.protocol.winget;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class WingetExceptionTest {

  @Test
  void factoriesCarryTheStatusAndStableCodeOfTheRestApi() {
    assertError(WingetException.badRequest("m"), 400, "InvalidRequest");
    assertError(WingetException.forbidden("m"), 403, "Forbidden");
    assertError(WingetException.notFound("m"), 404, "NotFound");
    assertError(WingetException.methodNotAllowed("m"), 405, "MethodNotAllowed");
    assertError(WingetException.conflict("m"), 409, "Conflict");
    assertError(WingetException.payloadTooLarge("m"), 413, "PayloadTooLarge");
    assertError(WingetException.unsupportedMediaType("m"), 415, "UnsupportedMediaType");
    assertError(WingetException.upstream("m"), 502, "UpstreamError");
    assertError(WingetException.unavailable("m"), 503, "Unavailable");
  }

  private static void assertError(WingetException error, int status, String code) {
    assertEquals(status, error.status());
    assertEquals(code, error.code());
  }
}
