package com.github.klboke.kkrepo.server.config;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.protocol.docker.DockerConstants;
import com.github.klboke.kkrepo.protocol.docker.DockerDigest;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.CreateCommand;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.GroupSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.HostedSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.UpdateCommand;
import com.github.klboke.kkrepo.server.repositories.RepositoryService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

/** Registry V2 over two independent application contexts and a shared MySQL or PostgreSQL catalog. */
final class DockerWritableGroupSmokeChecks {
  private static final HttpClient HTTP = HttpClient.newHttpClient();
  private static final String GROUP = "/v2/images/team/app/";
  private static final String WRITER = "/v2/images-write/team/app/";
  private static final String SOURCE = "/v2/images-source/team/app/";

  static void exercise(ConfigurableApplicationContext first, ConfigurableApplicationContext second)
      throws Exception {
    var repositories = first.getBean(RepositoryService.class);
    var members = List.of("images-write", "images-source");
    for (String member : members) {
      repositories.create(new CreateCommand(member, "docker-hosted", true, "smoke-file", true,
          new HostedSettings("ALLOW_ONCE", null, null), null, null, null, null, null));
    }
    repositories.create(new CreateCommand("images", "docker-group", true, "smoke-file", true,
        null, null, null, null, null, new GroupSettings(members, members.getFirst())));

    String upload = start(first, GROUP);
    request(second, "GET", upload, null, 204);
    request(second, "GET", upload.replace("team/app", "team/other"), null, 404);
    request(second, "DELETE", upload, null, 204);
    request(first, "GET", upload, null, 404);

    byte[] config = "{}".getBytes(StandardCharsets.UTF_8);
    String configDigest = DockerDigest.sha256(config).value();
    upload = start(first, GROUP);
    request(second, "PATCH", upload, config, 202);
    request(first, "PUT", upload + "?digest=" + configDigest, null, 201);
    assertArrayEquals(config, request(second, "GET", WRITER + "blobs/" + configDigest, null, 200).body());

    // A push client skips this layer when the group HEAD succeeds via another member.
    byte[] layer = "shared layer only in second member".getBytes(StandardCharsets.UTF_8);
    String digest = DockerDigest.sha256(layer).value();
    request(first, "PUT", start(first, SOURCE) + "?digest=" + digest, layer, 201);
    byte[] sibling = "another layer in the second member".getBytes(StandardCharsets.UTF_8);
    String siblingDigest = DockerDigest.sha256(sibling).value();
    request(second, "PUT", start(second, SOURCE) + "?digest=" + siblingDigest, sibling, 201);
    request(second, "HEAD", GROUP + "blobs/" + digest, null, 200);
    request(second, "HEAD", WRITER + "blobs/" + digest, null, 404);
    byte[] manifest = ("""
        {"schemaVersion":2,"mediaType":"application/vnd.oci.image.manifest.v1+json",
         "config":{"mediaType":"application/vnd.oci.image.config.v1+json","digest":"%s","size":%d},
         "layers":[{"mediaType":"application/vnd.oci.image.layer.v1.tar","digest":"%s","size":%d},
                   {"mediaType":"application/vnd.oci.image.layer.v1.tar","digest":"%s","size":%d}]}
        """).formatted(configDigest, config.length, digest, layer.length, siblingDigest, sibling.length)
        .getBytes(StandardCharsets.UTF_8);
    String ref = "manifests/v1";
    request(first, "PUT", GROUP + ref, manifest, 201);
    request(second, "PUT", GROUP + ref, manifest, 403);
    request(first, "DELETE", GROUP + ref, null, 405);
    request(second, "DELETE", GROUP + "blobs/" + digest, null, 405);
    request(second, "DELETE", SOURCE + "blobs/" + digest, null, 202);
    request(first, "DELETE", SOURCE + "blobs/" + siblingDigest, null, 202);
    assertArrayEquals(sibling, request(second, "GET", WRITER + "blobs/" + siblingDigest, null, 200).body());
    assertArrayEquals(manifest, request(second, "GET", GROUP + ref, null, 200).body());
    assertArrayEquals(layer, request(first, "GET", WRITER + "blobs/" + digest, null, 200).body());
    request(second, "POST", "/v2/images/team/other/blobs/uploads/?mount=" + digest
        + "&from=images/team/app", null, 201);

    upload = start(second, GROUP);
    repositories.update("images", new UpdateCommand(null, null, null, null, null, null, null, null,
        new GroupSettings(members.reversed(), "images-source")));
    request(second, "PUT", upload + "?digest=" + digest, layer, 404);
    repositories.update("images", new UpdateCommand(null, null, null, null, null, null, null, null,
        new GroupSettings(members)));
    request(second, "POST", GROUP + "blobs/uploads/", null, 405);
  }

  private static String start(ConfigurableApplicationContext node, String prefix) throws Exception {
    var response = request(node, "POST", prefix + "blobs/uploads/", null, 202);
    String path = URI.create(response.headers().firstValue("Location").orElseThrow()).getPath();
    assertTrue(path.startsWith(prefix + "blobs/uploads/"), path);
    return path;
  }

  private static HttpResponse<byte[]> request(ConfigurableApplicationContext node, String method, String path,
      byte[] body, int expected) throws Exception {
    int port = ((WebServerApplicationContext) node).getWebServer().getPort();
    var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
        .timeout(Duration.ofSeconds(20))
        .header("Authorization", "Basic " + Base64.getEncoder().encodeToString(
            "admin:SmokeAdmin1234!".getBytes(StandardCharsets.UTF_8)))
        .header("Content-Type", path.contains("/manifests/")
            ? DockerConstants.MEDIA_TYPE_OCI_MANIFEST : "application/octet-stream")
        .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body))
        .build();
    var response = HTTP.send(request, HttpResponse.BodyHandlers.ofByteArray());
    assertEquals(expected, response.statusCode(),
        () -> method + " " + path + " " + new String(response.body(), StandardCharsets.UTF_8));
    return response;
  }
}
