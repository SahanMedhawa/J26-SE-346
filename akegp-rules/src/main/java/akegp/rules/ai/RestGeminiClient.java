package akegp.rules.ai;

import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
public class RestGeminiClient implements GeminiClient {
  private static final Logger log = LoggerFactory.getLogger(RestGeminiClient.class);
  private final RestClient client;
  private final String key;
  private final String model;
  private final String thinkingLevel;
  private final JsonMapper json = JsonMapper.builder()
      .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

  @org.springframework.beans.factory.annotation.Autowired
  public RestGeminiClient(
      @Value("${AKEGP_GEMINI_API_KEY:}") String key,
      @Value("${akegp.gemini.model:gemini-3.1-flash-lite}") String model,
      @Value("${akegp.gemini.timeout-ms:120000}") int timeout,
      @Value("${akegp.gemini.thinking-level:LOW}") String thinkingLevel) {
    this(configuredClient(timeout), key, model, thinkingLevel);
    log.info("Gemini configuration: keyConfigured={}, model={}, thinkingLevel={}, connectTimeoutMs=10000, readTimeoutMs={}, transport=SimpleClientHttpRequestFactory",
        key != null && !key.isBlank(), safeModel(), safeThinkingLevel(), Math.clamp(timeout, 1000, 120000));
  }

  public RestGeminiClient(String key, String model, int timeout) {
    this(key, model, timeout, "LOW");
  }

  // Injectable transport for quota-free HTTP contract tests.
  public RestGeminiClient(RestClient client, String key, String model) {
    this(client, key, model, "LOW");
  }

  public RestGeminiClient(RestClient client, String key, String model, String thinkingLevel) {
    this.client = client;
    this.key = key;
    this.model = model;
    this.thinkingLevel = thinkingLevel == null ? "" : thinkingLevel.toUpperCase(java.util.Locale.ROOT);
  }

  private static RestClient configuredClient(int timeout) {
    var factory = new SimpleClientHttpRequestFactory();
    factory.setConnectTimeout(10000);
    factory.setReadTimeout(Math.clamp(timeout, 1000, 120000));
    return RestClient.builder().requestFactory(factory).build();
  }

  @Override
  public JsonNode generate(String instructions, String data, Map<String, Object> schema) {
    if (key == null || key.isBlank()) throw new GenerationException(HttpStatus.SERVICE_UNAVAILABLE,
        "AI generation is not configured. Set AKEGP_GEMINI_API_KEY on the backend. Manual creation remains available.");
    if (!model.matches("[a-zA-Z0-9._-]+")) throw new GenerationException(HttpStatus.SERVICE_UNAVAILABLE,
        "The configured Gemini model identifier is invalid.");
    if (!validThinkingLevel()) throw new GenerationException(HttpStatus.SERVICE_UNAVAILABLE,
        "The configured Gemini thinking level must be LOW, MEDIUM, HIGH or DEFAULT.");
    var generationConfig = new java.util.LinkedHashMap<String, Object>();
    generationConfig.put("responseMimeType", "application/json");
    generationConfig.put("responseSchema", schema);
    // This is a ceiling, not a requested response length. Preserve room for multi-rule ADRs.
    generationConfig.put("maxOutputTokens", 16384);
    if (!thinkingLevel.equals("DEFAULT"))
      generationConfig.put("thinkingConfig", Map.of("thinkingLevel", thinkingLevel));
    var body = Map.of(
        "systemInstruction", Map.of("parts", List.of(Map.of("text", instructions))),
        "contents", List.of(Map.of("role", "user", "parts", List.of(Map.of("text", data)))),
        "generationConfig", generationConfig);
    long started = System.nanoTime();
    int[] upstreamStatus = {-1};
    try {
      byte[] requestBody = json.writeValueAsBytes(body);
      log.info("Gemini started: model={}, thinkingLevel={}, requestBytes={}, instructionChars={}, dataChars={}, schemaBytes={}, maxOutputTokens=16384",
          safeModel(), safeThinkingLevel(), requestBody.length, instructions.length(), data.length(), json.writeValueAsBytes(schema).length);
      return client.post()
          .uri("https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent")
          .header("x-goog-api-key", key)
          .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
          .accept(org.springframework.http.MediaType.APPLICATION_JSON)
          .contentLength(requestBody.length).body(requestBody)
          .exchange((request, response) -> {
            int status = response.getStatusCode().value();
            upstreamStatus[0] = status;
            if (status == 429) throw new GenerationException(HttpStatus.TOO_MANY_REQUESTS,
                "Gemini rate limit reached. Wait before retrying generation.");
            if (status == 401 || status == 403) throw new GenerationException(HttpStatus.SERVICE_UNAVAILABLE,
                "Gemini authentication failed. Check the backend API key and model access.");
            if (status != 200) throw new GenerationException(HttpStatus.BAD_GATEWAY,
                "Gemini is unavailable or rejected the request. Retry later or check the configured model.");
            byte[] bytes = response.getBody().readNBytes(1_048_577);
            if (bytes.length > 1_048_576) throw GenerationException.invalid();
            JsonNode root = json.readTree(bytes);
            if (root == null || !root.path("candidates").isArray()
                || root.path("candidates").size() != 1) throw GenerationException.invalid();
            JsonNode candidate = root.path("candidates").get(0);
            if (!"STOP".equals(candidate.path("finishReason").asString())) throw GenerationException.invalid();
            JsonNode parts = candidate.path("content").path("parts");
            if (!parts.isArray()) throw GenerationException.invalid();
            StringBuilder output = new StringBuilder();
            for (JsonNode part : parts) {
              if (part.path("thought").asBoolean(false)) continue;
              if (!part.path("text").isString()) throw GenerationException.invalid();
              output.append(part.path("text").asString());
            }
            JsonNode result = json.readTree(output.toString());
            if (result == null || !result.isObject()) throw GenerationException.invalid();
            log.info("Gemini completed: model={}, upstreamStatus={}, durationMs={}, finishReason=STOP, promptTokens={}, candidateTokens={}, thoughtTokens={}",
                safeModel(), status, elapsed(started), root.path("usageMetadata").path("promptTokenCount").asInt(-1),
                root.path("usageMetadata").path("candidatesTokenCount").asInt(-1),
                root.path("usageMetadata").path("thoughtsTokenCount").asInt(-1));
            return result;
          });
    } catch (JacksonException e) {
      logFailure(e, "invalid_json", upstreamStatus[0], started);
      throw GenerationException.invalid();
    } catch (GenerationException e) {
      logFailure(e, "upstream_rejection_or_invalid_response", upstreamStatus[0], started);
      throw e;
    } catch (RestClientException e) {
      int status = e instanceof RestClientResponseException response ? response.getStatusCode().value() : upstreamStatus[0];
      logFailure(e, failureCategory(e), status, started);
      String category = failureCategory(e);
      throw new GenerationException(HttpStatus.SERVICE_UNAVAILABLE,
          category.equals("read_timeout")
              ? "Gemini did not respond within the configured read timeout. Please retry later. Manual creation remains available."
              : "Gemini could not be reached. Please retry later. Manual creation remains available.");
    }
  }

  private String safeModel() { return model != null && model.matches("[a-zA-Z0-9._-]+") ? model : "invalid"; }
  private boolean validThinkingLevel() { return List.of("LOW", "MEDIUM", "HIGH", "DEFAULT").contains(thinkingLevel); }
  private String safeThinkingLevel() { return validThinkingLevel() ? thinkingLevel : "invalid"; }
  private static long elapsed(long started) { return (System.nanoTime() - started) / 1_000_000; }
  private void logFailure(Throwable failure, String category, int status, long started) {
    // Deliberately omit exception messages/stack traces: converters and transports can embed bodies,
    // headers, proxy credentials and URLs. Fixed categories plus cause types are the safe diagnosis.
    var causes = new java.util.ArrayList<String>();
    var seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Throwable, Boolean>());
    for (Throwable cause = failure; cause != null && seen.add(cause) && causes.size() < 12; cause = cause.getCause())
      causes.add(cause.getClass().getName());
    log.warn("Gemini failed: model={}, durationMs={}, upstreamStatus={}, category={}, exceptionType={}, causeTypes={}",
        safeModel(), elapsed(started), status == -1 ? "unavailable" : status, category,
        failure.getClass().getName(), String.join(" -> ", causes));
  }
  private static String failureCategory(Throwable failure) {
    var seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Throwable, Boolean>());
    for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
      if (cause instanceof javax.net.ssl.SSLException) return "tls_failure";
      if (cause instanceof java.net.SocketTimeoutException) {
        // Inspect only for classification; never emit the potentially sensitive raw message.
        return cause.getMessage() != null && cause.getMessage().toLowerCase(java.util.Locale.ROOT).contains("connect")
            ? "connect_timeout" : "read_timeout";
      }
      if (cause instanceof java.net.UnknownHostException) return "dns_failure";
      if (cause instanceof java.net.ConnectException) return "connection_failure";
      if (cause instanceof java.net.ProtocolException) return "http_protocol_failure";
      if (cause instanceof org.springframework.http.converter.HttpMessageConversionException) return "request_serialization_failure";
    }
    return "rest_client_failure";
  }
}
