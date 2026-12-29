package com.github.klboke.kkrepo.storage.s3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.aliyun.credentials.http.CompatibleUrlConnClient;
import com.aliyun.credentials.http.FormatType;
import com.aliyun.credentials.http.HttpRequest;
import com.aliyun.credentials.http.HttpResponse;
import com.aliyun.credentials.models.CredentialModel;
import com.aliyun.credentials.provider.ECSMetadataServiceCredentialsFetcher;
import com.aliyun.credentials.provider.RefreshResult;
import com.aliyun.credentials.utils.AuthUtils;
import com.aliyun.sdk.service.oss2.models.HeadObjectRequest;
import com.github.klboke.kkrepo.core.http.OutboundTlsTrust;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OssRoleCredentialsTest {
  private static final HeadObjectRequest HEAD = HeadObjectRequest.newBuilder().bucket("bucket").key("object").build();
  private long now = System.currentTimeMillis();
  private final OssClientFactory factory = new OssClientFactory(
      OutboundTlsTrust.defaults(), null, Duration.ZERO, new OssRoleCredentials(() -> now));
  private final List<String> tokens = new CopyOnWriteArrayList<>();
  private HttpServer oss;

  @BeforeEach
  void startOss() throws IOException {
    oss = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    oss.createContext("/", exchange -> {
      try (exchange) {
        tokens.add(exchange.getRequestHeaders().getFirst("x-oss-security-token"));
        exchange.sendResponseHeaders(200, -1);
      }
    });
    oss.start();
  }

  @AfterEach
  void stopOss() {
    factory.shutdown();
    oss.stop(0);
  }

  @Test
  void concurrentRequestsAcrossStoresShareOneEcsSession() throws Exception {
    var fetches = new AtomicInteger();
    var session = CredentialModel.builder().accessKeyId("demo").accessKeySecret("secret")
        .securityToken("ecs-session").expiration(System.currentTimeMillis() + 3_600_000).build();
    try (var env = mockStatic(AuthUtils.class);
         var metadata = mockConstruction(ECSMetadataServiceCredentialsFetcher.class, (fetcher, context) ->
             when(fetcher.fetch(any())).thenAnswer(call -> {
               fetches.incrementAndGet();
               return RefreshResult.builder(session).staleTime(session.getExpiration() - 900_000).build();
             }));
         var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var first = factory.client(config(1, "ecs-ram-role"));
      var second = factory.client(config(2, "ecs-ram-role"));
      assertEquals(1, metadata.constructed().size());
      assertEquals(0, fetches.get());
      var start = new CountDownLatch(1);
      var calls = new ArrayList<Future<?>>();
      for (int i = 0; i < 32; i++) {
        var client = i % 2 == 0 ? first : second;
        calls.add(workers.submit(() -> {
          start.await();
          return client.headObject(HEAD);
        }));
      }
      start.countDown();
      for (var call : calls) call.get(15, TimeUnit.SECONDS);
      factory.invalidate(1);
      second.headObject(HEAD);
      factory.client(config(1, "ecs-ram-role")).headObject(HEAD);
      assertEquals(1, fetches.get());
      assertEquals(34, tokens.size());
      assertTrue(tokens.stream().allMatch("ecs-session"::equals));
    }
  }

  @Test
  void oidcRefreshRereadsProjectedTokenAndReusesTheOssClient(@TempDir Path directory) throws IOException {
    Path token = Files.writeString(directory.resolve("token"), "projected-first");
    List<String> exchanges = new ArrayList<>();
    try (var env = mockStatic(AuthUtils.class, CALLS_REAL_METHODS);
         var transport = mockConstruction(CompatibleUrlConnClient.class, (client, context) ->
             when(client.syncInvoke(any())).thenAnswer(call -> {
               HttpRequest request = call.getArgument(0);
               assertTrue(request.getSysUrl().contains("Action=AssumeRoleWithOIDC"));
               exchanges.add(request.getHttpContentString());
               // The first session is inside the SDK's refresh window. No wall-clock sleeps.
               int number = exchanges.size();
               return response(request, "{\"Credentials\":" + sessionJson("sts-" + number, number == 1 ? 600 : 3600) + "}");
             }))) {
      env.when(AuthUtils::getEnvironmentRoleArn).thenReturn("demo-role");
      env.when(AuthUtils::getEnvironmentOIDCProviderArn).thenReturn("demo-issuer");
      env.when(AuthUtils::getEnvironmentOIDCToken).thenReturn(null);
      env.when(AuthUtils::getEnvironmentOIDCTokenFilePath).thenReturn(token.toString());
      var config = config(1, "oidc-role-arn");
      var client = factory.client(config);
      client.headObject(HEAD);
      Files.writeString(token, "projected-second");
      client.headObject(HEAD);
      now += Duration.ofMinutes(6).toMillis();
      client.headObject(HEAD);
      client.headObject(HEAD);
      assertSame(client, factory.client(config));
      assertEquals(List.of("sts-1", "sts-1", "sts-2", "sts-2"), tokens);
      assertEquals(2, exchanges.size());
      assertTrue(exchanges.getFirst().contains("OIDCToken=projected-first"));
      assertTrue(exchanges.getLast().contains("OIDCToken=projected-second"));
      assertTrue(exchanges.getLast().contains("OIDCProviderArn=demo-issuer"));
      assertTrue(exchanges.getLast().contains("RoleArn=demo-role"));
    }
  }

  @Test
  void ecsUsesMetadataTokenAndDoesNotFallBackToStaticKeys() {
    List<String> paths = new ArrayList<>();
    try (var env = mockStatic(AuthUtils.class);
         var transport = mockConstruction(CompatibleUrlConnClient.class, (client, context) ->
             when(client.syncInvoke(any())).thenAnswer(call -> {
               HttpRequest request = call.getArgument(0);
               paths.add(request.getSysUrl());
               if (request.getSysUrl().endsWith("/api/token")) return response(request, "imds-token");
               assertEquals("imds-token", request.getSysHeaders().get("X-aliyun-ecs-metadata-token"));
               if (request.getSysUrl().endsWith("/security-credentials/")) return response(request, "demo-role");
               assertTrue(request.getSysUrl().endsWith("/security-credentials/demo-role"));
               return response(request, sessionJson("ecs", 3600));
             }))) {
      var config = config(1, "ecs-ram-role");
      var client = factory.client(config);
      client.headObject(HEAD);
      client.headObject(HEAD);
      assertEquals(List.of("ecs", "ecs"), tokens);
      assertEquals(1, paths.stream().filter(path -> path.endsWith("/demo-role")).count());
      var oidc = config(1, "oidc-role-arn");
      assertNotEquals(config.signature(), oidc.signature());
      assertEquals(List.of("credentials"), config.differingFields(oidc));
      assertThrows(IllegalArgumentException.class, () -> factory.client(oidc));
      assertSame(client, factory.client(config));
    }
  }

  @Test
  void aSlowRefreshDoesNotBlockOtherRequestsWithAValidSession() throws Exception {
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var attempts = new AtomicInteger();
    try (var env = mockStatic(AuthUtils.class);
         var metadata = mockConstruction(ECSMetadataServiceCredentialsFetcher.class, (fetcher, context) ->
             when(fetcher.fetch(any())).thenAnswer(call -> {
               int attempt = attempts.incrementAndGet();
               if (attempt > 1) {
                 started.countDown();
                 assertTrue(release.await(10, TimeUnit.SECONDS));
               }
               var session = CredentialModel.builder().accessKeyId("demo").accessKeySecret("secret")
                   .securityToken("session-" + attempt).expiration(now + 3_600_000).build();
               return RefreshResult.builder(session).staleTime(now + 2_700_000).build();
             }));
         var roles = new OssRoleCredentials(() -> now);
         var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var source = roles.provider(S3CredentialSource.ECS_RAM_ROLE);
      assertEquals("session-1", source.getCredentials().securityToken());
      now += 2_700_000;
      var refreshing = workers.submit(source::getCredentials);
      try {
        assertTrue(started.await(5, TimeUnit.SECONDS));
        var concurrent = workers.submit(source::getCredentials);
        assertEquals("session-1", concurrent.get(3, TimeUnit.SECONDS).securityToken());
      } finally {
        release.countDown();
      }
      assertEquals("session-2", refreshing.get(5, TimeUnit.SECONDS).securityToken());
      assertEquals("session-2", source.getCredentials().securityToken());
      assertEquals(2, attempts.get());
    }
  }

  @Test
  void failedRefreshBacksOffAndNeverUsesAnExpiredSession() {
    var attempts = new AtomicInteger();
    var session = CredentialModel.builder().accessKeyId("demo").accessKeySecret("secret")
        .securityToken("still-valid").expiration(now + 10_000).build();
    try (var env = mockStatic(AuthUtils.class);
         var metadata = mockConstruction(ECSMetadataServiceCredentialsFetcher.class, (fetcher, context) ->
             when(fetcher.fetch(any())).thenAnswer(call -> {
               int attempt = attempts.incrementAndGet();
               if (attempt == 1) return RefreshResult.builder(session).staleTime(now + 8_000).build();
               if (attempt <= 3) throw new IllegalStateException("simulated outage");
               var value = CredentialModel.builder().accessKeyId("demo").accessKeySecret("secret")
                   .securityToken(attempt == 4 ? "" : "recovered").expiration(now + 3_600_000).build();
               return RefreshResult.builder(value).staleTime(now + 2_700_000).build();
             }));
         var roles = new OssRoleCredentials(() -> now)) {
      assertThrows(IllegalArgumentException.class, () -> roles.provider(S3CredentialSource.DEFAULT));
      var source = roles.provider(S3CredentialSource.ECS_RAM_ROLE);
      assertEquals("still-valid", source.getCredentials().securityToken());
      now += 8_000;
      assertEquals("still-valid", source.getCredentials().securityToken());
      assertEquals("still-valid", source.getCredentials().securityToken());
      assertEquals(2, attempts.get());
      now += 2_000;
      assertThrows(IllegalStateException.class, source::getCredentials);
      assertThrows(IllegalStateException.class, source::getCredentials);
      assertEquals(3, attempts.get());
      now += 5_000;
      assertThrows(IllegalStateException.class, source::getCredentials);
      assertEquals(4, attempts.get());
      now += 5_000;
      assertEquals("recovered", source.getCredentials().securityToken());
      assertEquals(5, attempts.get());
    }
  }

  @Test
  void aProviderFailureDoesNotExposeTheCredentialResponseOrSendAnOssRequest() {
    try (var env = mockStatic(AuthUtils.class);
         var metadata = mockConstruction(ECSMetadataServiceCredentialsFetcher.class, (fetcher, context) ->
             when(fetcher.fetch(any())).thenThrow(new IllegalStateException("sensitive-session-material")))) {
      var client = factory.client(config(1, "ecs-ram-role"));
      var failure = assertThrows(RuntimeException.class, () -> client.headObject(HEAD));
      assertFalse(failure.toString().contains("sensitive-session-material"));
      assertTrue(tokens.isEmpty());
      verify(metadata.constructed().getFirst()).fetch(any());
    }
  }

  private S3BlobStoreConfig config(long id, String source) {
    return S3BlobStoreConfig.of(id, "oss", "http://127.0.0.1:" + oss.getAddress().getPort(),
        "cn-hangzhou", "bucket", "", Map.of("engine", "oss-native", "credentialSource", source));
  }

  private static String sessionJson(String token, int lifetimeSeconds) {
    Instant expiration = Instant.now().plusSeconds(lifetimeSeconds).truncatedTo(ChronoUnit.SECONDS);
    return """
        {"Code":"Success","AccessKeyId":"demo","AccessKeySecret":"secret",
         "SecurityToken":"%s","Expiration":"%s"}
        """.formatted(token, expiration);
  }

  private static HttpResponse response(HttpRequest request, String body) {
    var response = new HttpResponse(request.getSysUrl());
    response.setResponseCode(200);
    response.setHttpContent(body.getBytes(StandardCharsets.UTF_8), "UTF-8", FormatType.JSON);
    return response;
  }
}
