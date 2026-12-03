package tech.wenisch.smtp2x.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tech.wenisch.smtp2x.config.Smtp2xProperties;
import tech.wenisch.smtp2x.domain.InboundAttachment;
import tech.wenisch.smtp2x.domain.InboundMessage;

class MattermostDirectMessageActionHandlerTest {
  @TempDir Path temporaryDirectory;
  private final ObjectMapper json = new ObjectMapper();
  private final SecretCipher secrets = new SecretCipher(new Smtp2xProperties("", null,
      new Smtp2xProperties.Crypto("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="), null, null));
  /** Request line to the status and body the fake Mattermost server answers with. */
  private final Map<String, Reply> replies = new ConcurrentHashMap<>();
  private final List<String> requests = new CopyOnWriteArrayList<>();
  private final List<String> posts = new CopyOnWriteArrayList<>();
  private final List<String> tokens = new CopyOnWriteArrayList<>();
  private HttpServer server;
  private int failPostNumber;
  private int failPostStatus;

  private record Reply(int status, String body) {}

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress(0), 0);
    server.createContext("/", exchange -> {
      String request = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath();
      String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      requests.add(request);
      tokens.add(exchange.getRequestHeaders().getFirst("Authorization"));
      Reply reply = replies.getOrDefault(request, new Reply(404, "{}"));
      if (request.equals("POST /api/v4/posts")) {
        posts.add(body);
        if (posts.size() == failPostNumber) reply = new Reply(failPostStatus, "{}");
      }
      byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(reply.status(), bytes.length);
      exchange.getResponseBody().write(bytes);
      exchange.close();
    });
    server.start();
    reply("GET /api/v4/users/me", 200, "{\"id\":\"bot\"}");
    reply("GET /api/v4/users/email/ops@example.com", 200, "{\"id\":\"ops\",\"delete_at\":0}");
    reply("GET /api/v4/users/username/alice", 200, "{\"id\":\"alice\",\"delete_at\":0}");
    reply("POST /api/v4/channels/direct", 201, "{\"id\":\"channel\"}");
    reply("POST /api/v4/files", 201, "{\"file_infos\":[{\"id\":\"file-1\"}]}");
    reply("POST /api/v4/posts", 201, "{\"id\":\"post\"}");
  }

  @AfterEach void stop() { server.stop(0); }

  @Test
  void messagesEmailRecipientsAndMappedUsers() throws Exception {
    var config = config();
    config.putObject("userMappings").putArray("Team@Example.com").add("@Alice");

    var result = deliver(message(List.of("OPS@example.com", "team@example.com")), config);

    assertThat(result.remoteUrl()).isEmpty();
    assertThat(result.warnings()).isEmpty();
    assertThat(result.diagnostics())
        .isEqualTo("Mattermost direct message sent to ops@example.com, @alice");
    assertThat(posts).hasSize(2);
    JsonNode post = json.readTree(posts.getFirst());
    assertThat(post.path("channel_id").asText()).isEqualTo("channel");
    assertThat(post.path("message").asText()).isEqualTo("Database unavailable");
    assertThat(post.has("file_ids")).isFalse();
    assertThat(tokens).containsOnly("Bearer bot-token");
  }

  @Test
  void oneUnknownOrDeactivatedUserStopsEveryMessage() {
    reply("GET /api/v4/users/email/gone@example.com", 200, "{\"id\":\"gone\",\"delete_at\":5}");

    var failure = failure(message(
        List.of("ops@example.com", "nobody@example.com", "gone@example.com")), config());

    assertThat(failure.retryable()).isFalse();
    assertThat(failure.getMessage())
        .contains("nobody@example.com", "gone@example.com", "no messages were sent")
        .doesNotContain("ops@example.com");
    assertThat(requests).noneMatch(request -> request.startsWith("POST"));
  }

  @Test
  void explainsHiddenEmailAddresses() {
    reply("GET /api/v4/users/email/ops@example.com", 403, "{}");

    var failure = failure(message(List.of("ops@example.com")), config());

    assertThat(failure.retryable()).isFalse();
    assertThat(failure.getMessage()).contains("Show email address");
  }

  @Test
  void rateLimitBeforeAnyMessageIsRetried() {
    failPostNumber = 1;
    failPostStatus = 429;

    var failure = failure(message(List.of("ops@example.com")), config());

    assertThat(failure.retryable()).isTrue();
  }

  @Test
  void failureAfterAFirstMessageIsNotRetried() {
    failPostNumber = 2;
    failPostStatus = 503;

    var failure = failure(message(List.of("ops@example.com", "@alice")), config());

    assertThat(failure.retryable()).isFalse();
    assertThat(failure.getMessage()).contains("sent to ops@example.com but not to @alice");
  }

  @Test
  void attachesFilesAndRewritesInlineReferences() throws Exception {
    var result = deliver(messageWithImage(), config().put("textTemplate", "{{body}}"));

    assertThat(result.warnings()).isEmpty();
    JsonNode post = json.readTree(posts.getFirst());
    assertThat(post.at("/file_ids/0").asText()).isEqualTo("file-1");
    assertThat(post.path("message").asText())
        .isEqualTo("Graph: *See attached file “graph.png”.*");
  }

  @Test
  void failedUploadStillSendsTheMessageWithAWarning() throws Exception {
    reply("POST /api/v4/files", 403, "{}");

    var result = deliver(messageWithImage(), config().put("textTemplate", "{{body}}"));

    assertThat(result.warnings()).isEqualTo("Could not upload attachment graph.png");
    JsonNode post = json.readTree(posts.getFirst());
    assertThat(post.has("file_ids")).isFalse();
    assertThat(post.path("message").asText()).contains("was not transferred");
  }

  @Test
  void shortensOversizedMessages() throws Exception {
    var result = deliver(message(List.of("ops@example.com")),
        config().put("textTemplate", "x".repeat(20000)));

    assertThat(result.warnings()).contains("shortened");
    assertThat(json.readTree(posts.getFirst()).path("message").asText()).hasSize(16383);
  }

  private void reply(String request, int status, String body) {
    replies.put(request, new Reply(status, body));
  }

  private ObjectNode config() {
    return json.createObjectNode()
        .put("baseUrl", "http://localhost:" + server.getAddress().getPort() + "/")
        .put("accessToken", secrets.encrypt("bot-token"))
        .put("textTemplate", "{{subject}}");
  }

  private DeliveryResult deliver(MessageData data, ObjectNode config) throws DeliveryException {
    return new MattermostDirectMessageActionHandler(json, secrets, new ActionHttpClientFactory())
        .deliver(data, config);
  }

  private DeliveryException failure(MessageData data, ObjectNode config) {
    return catchThrowableOfType(DeliveryException.class, () -> deliver(data, config));
  }

  private MessageData message(List<String> recipients) {
    return new MessageData(new InboundMessage("monitor@example.com", "[]", "Database unavailable",
        "Connection refused", null, "unused"), new ArrayList<>(recipients), List.of());
  }

  private MessageData messageWithImage() throws Exception {
    Path image = temporaryDirectory.resolve("graph.png");
    Files.writeString(image, "image");
    var email = new InboundMessage("monitor@example.com", "[]", "Database unavailable",
        "Graph: ![latency](cid:graph-1)", null, "unused");
    return new MessageData(email, List.of("ops@example.com"), List.of(new InboundAttachment(
        email.getId(), "graph.png", "image/png", "graph-1", "inline", image.toString(),
        Files.size(image))));
  }
}
