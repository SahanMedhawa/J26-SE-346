package akegp.rules;

import static org.junit.jupiter.api.Assertions.*;
import akegp.rules.ai.*;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

/** Real socket/serialization tests against loopback only; no provider access or quota. */
class GeminiHttpTransportTest {
  static final byte[] RESPONSE = """
      {"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"{\\"rules\\":[],\\"unresolvedConstraints\\":[]}"}]}}]}
      """.getBytes(StandardCharsets.UTF_8);
  record Request(String contentType, String accept, String key, String contentLength, String transferEncoding, byte[] body) {}

  @Test void actualTransportSendsJsonHeaderAndSchemaWithFixedLength() throws Exception {
    var captured = new AtomicReference<Request>();
    var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", exchange -> {
      byte[] body = exchange.getRequestBody().readAllBytes();
      var headers = exchange.getRequestHeaders();
      captured.set(new Request(headers.getFirst("Content-Type"), headers.getFirst("Accept"),
          headers.getFirst("x-goog-api-key"), headers.getFirst("Content-Length"), headers.getFirst("Transfer-Encoding"), body));
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(200, RESPONSE.length);
      try (var output = exchange.getResponseBody()) { output.write(RESPONSE); }
    });
    server.start();
    try {
      var client = client(server, 2000);
      assertTrue(client.generate(RuleGenerationService.instructions(), "Synthetic ADR", RuleGenerationService.schema()).path("rules").isArray());
      Request sent = captured.get();
      assertEquals("application/json", sent.contentType()); assertEquals("application/json", sent.accept());
      assertEquals("test-only-key", sent.key()); assertEquals(sent.body().length, Integer.parseInt(sent.contentLength()));
      assertNull(sent.transferEncoding());
      var root = JsonMapper.builder().build().readTree(sent.body());
      assertEquals("LOW", root.path("generationConfig").path("thinkingConfig").path("thinkingLevel").asString());
      assertEquals(16384, root.path("generationConfig").path("maxOutputTokens").asInt());
      assertTrue(root.path("generationConfig").path("responseSchema").path("properties").path("rules").isObject());
      assertEquals("Synthetic ADR", root.path("contents").get(0).path("parts").get(0).path("text").asString());
      assertFalse(new String(sent.body(), StandardCharsets.UTF_8).contains("test-only-key"));
    } finally { server.stop(0); }
  }

  @Test void delayedResponseReproducesReadTimeoutAndCompletesWithinLargerAllowance() throws Exception {
    var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      server.setExecutor(executor);
      server.createContext("/", exchange -> {
        exchange.getRequestBody().readAllBytes();
        try {
          Thread.sleep(350); // Simulate generation before response headers arrive.
          exchange.sendResponseHeaders(200, RESPONSE.length);
          try (var output = exchange.getResponseBody()) { output.write(RESPONSE); }
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        catch (IOException ignored) { /* A client that timed out has already closed its socket. */ }
        finally { exchange.close(); }
      });
      server.start();
      try {
        var timeout = assertThrows(GenerationException.class,
            () -> client(server, 50).generate("Extract constraints", "Synthetic ADR", Map.of("type", "OBJECT")));
        assertTrue(timeout.getMessage().contains("read timeout"));
        assertTrue(client(server, 2000).generate("Extract constraints", "Synthetic ADR", Map.of("type", "OBJECT")).path("rules").isArray());
      } finally { server.stop(0); }
    }
  }

  private static RestGeminiClient client(HttpServer server, int timeout) {
    var factory = new SimpleClientHttpRequestFactory();
    factory.setConnectTimeout(1000); factory.setReadTimeout(timeout);
    URI loopback = URI.create("http://localhost:" + server.getAddress().getPort() + "/");
    // Reroute the production endpoint to the stub while retaining real HTTP/JSON behavior.
    var rest = RestClient.builder().requestFactory((uri, method) -> factory.createRequest(loopback, method)).build();
    return new RestGeminiClient(rest, "test-only-key", "gemini-3.8-flash");
  }
}
