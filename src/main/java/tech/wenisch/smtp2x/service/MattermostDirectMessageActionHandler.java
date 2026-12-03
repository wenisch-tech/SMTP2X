package tech.wenisch.smtp2x.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import tech.wenisch.smtp2x.domain.ActionType;
import tech.wenisch.smtp2x.domain.AppUser;
import tech.wenisch.smtp2x.domain.InboundAttachment;

/** Sends a private message from a bot account to every user an email is addressed to. */
@Component
public class MattermostDirectMessageActionHandler implements ActionHandler {
  private static final int MAX_FILES = 10;
  private static final int MAX_CHARACTERS = 16383;
  private final ObjectMapper json;
  private final SecretCipher secrets;
  private final ActionHttpClientFactory clients;

  public MattermostDirectMessageActionHandler(ObjectMapper json, SecretCipher secrets,
      ActionHttpClientFactory clients) {
    this.json = json;
    this.secrets = secrets;
    this.clients = clients;
  }

  @Override public ActionType type() { return ActionType.MATTERMOST_DIRECT_MESSAGE; }

  @Override
  public DeliveryResult deliver(MessageData data, JsonNode config) throws DeliveryException {
    try {
      Set<String> targets = targets(data.recipients(), config.path("userMappings"));
      if (targets.isEmpty())
        throw new DeliveryException("Mattermost direct message has no recipients", false);
      Session session = new Session(clients.forConfiguration(config),
          required(config, "baseUrl").replaceAll("/$", "") + "/api/v4",
          secrets.decrypt(required(config, "accessToken")));
      String botId = id(get(session, "/users/me"), "bot user");
      Map<String, String> users = resolve(session, targets);

      boolean upload = config.path("uploadAttachments").asBoolean(true);
      List<InboundAttachment> files = upload ? data.attachments() : List.of();
      Set<String> warnings = new LinkedHashSet<>();
      if (!upload && !data.attachments().isEmpty())
        warnings.add("Mattermost attachment upload is disabled");
      if (files.size() > MAX_FILES) {
        warnings.add("Only the first " + MAX_FILES + " attachments were uploaded");
        files = files.subList(0, MAX_FILES);
      }
      String text = MessageTemplate.render(
          config.path("textTemplate").asText("### {{subject}}\n\n{{body}}\n\n_From: {{from}}_"),
          data);

      // Prepare every channel before posting, so a failure here has not messaged anyone.
      Map<String, ObjectNode> posts = new LinkedHashMap<>();
      for (var user : users.entrySet()) {
        String channelId = directChannel(session, botId, user.getKey());
        Map<UUID, String> uploaded = upload(session, channelId, files, warnings);
        posts.put(user.getValue(),
            post(channelId, text, data.attachments(), uploaded, warnings));
      }
      send(session, posts);
      return new DeliveryResult("",
          "Mattermost direct message sent to " + String.join(", ", posts.keySet()),
          String.join("; ", warnings));
    } catch (DeliveryException e) {
      throw e;
    } catch (Exception e) {
      throw new DeliveryException("Mattermost direct message delivery failed", true, e);
    }
  }

  /** The addresses and usernames to message: mapped recipients are replaced by their targets. */
  private Set<String> targets(List<String> recipients, JsonNode userMappings) {
    Map<String, JsonNode> mappings = new LinkedHashMap<>();
    userMappings.fields().forEachRemaining(
        entry -> mappings.put(AppUser.normalize(entry.getKey()), entry.getValue()));
    Set<String> targets = new LinkedHashSet<>();
    for (String recipient : recipients) {
      if (recipient == null || recipient.isBlank()) continue;
      String address = AppUser.normalize(recipient);
      JsonNode mapped = mappings.get(address);
      if (mapped == null) targets.add(address);
      else if (mapped.isArray())
        mapped.forEach(target -> targets.add(AppUser.normalize(target.asText())));
      else targets.add(AppUser.normalize(mapped.asText()));
    }
    return targets;
  }

  /** Returns user ID to the first target that named the user; fails unless all targets exist. */
  private Map<String, String> resolve(Session session, Set<String> targets) {
    Map<String, String> users = new LinkedHashMap<>();
    List<String> unresolved = new ArrayList<>();
    for (String target : targets) {
      boolean username = target.startsWith("@") || !target.contains("@");
      String path = username
          ? "/users/username/" + encode(target.startsWith("@") ? target.substring(1) : target)
          : "/users/email/" + encode(target);
      JsonNode user = get(session, path);
      if (user == null || user.path("delete_at").asLong(0) > 0) unresolved.add(target);
      else users.putIfAbsent(id(user, "user"), target);
    }
    if (!unresolved.isEmpty()) {
      throw new DeliveryException("No active Mattermost user found for "
          + String.join(", ", unresolved) + "; no messages were sent", false);
    }
    return users;
  }

  /** Returns null when the user does not exist. */
  private JsonNode get(Session session, String path) {
    return session.client().get().uri(URI.create(session.api() + path))
        .header("Authorization", "Bearer " + session.token())
        .exchange((request, response) -> {
          if (response.getStatusCode().is2xxSuccessful())
            return json.readTree(response.getBody());
          int status = response.getStatusCode().value();
          boolean userLookup = !path.equals("/users/me");
          if (userLookup && (status == 400 || status == 404)) return null;
          if (status == 403 && path.startsWith("/users/email/")) {
            throw new DeliveryException("Mattermost refused the lookup by email; enable "
                + "\"Show email address\" or map recipients to @usernames", false);
          }
          throw failure(status);
        });
  }

  private String directChannel(Session session, String botId, String userId) throws Exception {
    ArrayNode members = json.createArrayNode().add(botId).add(userId);
    return id(postJson(session, "/channels/direct", members), "direct channel");
  }

  private Map<UUID, String> upload(Session session, String channelId,
      List<InboundAttachment> attachments, Set<String> warnings) {
    Map<UUID, String> uploaded = new LinkedHashMap<>();
    for (InboundAttachment attachment : attachments) {
      try {
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("channel_id", channelId);
        form.add("files", new FileSystemResource(Path.of(attachment.getContentPath())) {
          @Override public String getFilename() { return attachment.getFilename(); }
        });
        String response = session.client().post().uri(URI.create(session.api() + "/files"))
            .header("Authorization", "Bearer " + session.token())
            .contentType(MediaType.MULTIPART_FORM_DATA)
            .body(form).retrieve().body(String.class);
        String fileId = response == null ? ""
            : json.readTree(response).path("file_infos").path(0).path("id").asText();
        if (fileId.isBlank()) throw new IllegalStateException("No file ID returned");
        uploaded.put(attachment.getId(), fileId);
      } catch (Exception e) {
        warnings.add("Could not upload attachment " + attachment.getFilename());
      }
    }
    return uploaded;
  }

  private ObjectNode post(String channelId, String text, List<InboundAttachment> attachments,
      Map<UUID, String> uploaded, Set<String> warnings) {
    String message = AttachmentMarkdown.renderWithFiles(text, attachments, uploaded.keySet());
    if (message.codePointCount(0, message.length()) > MAX_CHARACTERS) {
      message = message.substring(0, message.offsetByCodePoints(0, MAX_CHARACTERS - 1)) + "…";
      warnings.add("The message was shortened to " + MAX_CHARACTERS + " characters");
    }
    ObjectNode post = json.createObjectNode();
    post.put("channel_id", channelId);
    post.put("message", message);
    if (!uploaded.isEmpty()) {
      ArrayNode ids = post.putArray("file_ids");
      uploaded.values().forEach(ids::add);
    }
    return post;
  }

  private void send(Session session, Map<String, ObjectNode> posts) throws Exception {
    List<String> sent = new ArrayList<>();
    for (var post : posts.entrySet()) {
      try {
        postJson(session, "/posts", post.getValue());
        sent.add(post.getKey());
      } catch (Exception e) {
        if (sent.isEmpty()) throw e;
        // An automatic retry would message the users in "sent" a second time.
        List<String> pending = posts.keySet().stream()
            .filter(target -> !sent.contains(target)).toList();
        throw new DeliveryException("Mattermost direct message sent to "
            + String.join(", ", sent) + " but not to " + String.join(", ", pending)
            + "; not retried automatically to avoid duplicates", false, e);
      }
    }
  }

  private JsonNode postJson(Session session, String path, JsonNode body) throws Exception {
    return session.client().post().uri(URI.create(session.api() + path))
        .header("Authorization", "Bearer " + session.token())
        .contentType(MediaType.APPLICATION_JSON).body(json.writeValueAsString(body))
        .exchange((request, response) -> {
          if (response.getStatusCode().is2xxSuccessful())
            return json.readTree(response.getBody());
          throw failure(response.getStatusCode().value());
        });
  }

  private DeliveryException failure(int status) {
    return new DeliveryException("Mattermost returned " + status, status == 429 || status >= 500);
  }

  private String id(JsonNode response, String label) {
    String id = response == null ? "" : response.path("id").asText();
    if (id.isBlank()) throw new DeliveryException("Mattermost returned no " + label, false);
    return id;
  }

  private String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
  }

  private String required(JsonNode config, String field) {
    String value = config.path(field).asText();
    if (value.isBlank())
      throw new DeliveryException("Mattermost action requires " + field, false);
    return value;
  }

  private record Session(RestClient client, String api, String token) {}
}
