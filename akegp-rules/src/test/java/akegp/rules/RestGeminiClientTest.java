package akegp.rules;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;
import akegp.rules.ai.*;
import java.net.SocketTimeoutException;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.*;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

class RestGeminiClientTest {
  final RestClient.Builder builder = RestClient.builder();
  final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
  final RestGeminiClient client = new RestGeminiClient(builder.build(), "test-only-key", "gemini-3.8-flash");
  final JsonMapper json = JsonMapper.builder().build();
  static final String URL = "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash:generateContent";

  String envelope(String text) {
    return json.writeValueAsString(Map.of("candidates", List.of(Map.of("finishReason", "STOP",
        "content", Map.of("parts", List.of(Map.of("text", text)))))));
  }
  @Test void sendsStructuredSchemaAndKeyInHeaderOnly() {
    server.expect(requestTo(URL)).andExpect(method(HttpMethod.POST))
        .andExpect(header("x-goog-api-key", "test-only-key"))
        .andExpect(header("Content-Type", "application/json"))
        .andExpect(jsonPath("$.systemInstruction.parts[0].text").value("instructions"))
        .andExpect(jsonPath("$.generationConfig.responseMimeType").value("application/json"))
        .andExpect(jsonPath("$.generationConfig.responseSchema.properties.rules.type").value("ARRAY"))
        .andExpect(jsonPath("$.generationConfig.thinkingConfig.thinkingLevel").value("LOW"))
        .andExpect(jsonPath("$.generationConfig.maxOutputTokens").value(16384))
        .andRespond(withSuccess(envelope("{\"rules\":[],\"unresolvedConstraints\":[]}"), MediaType.APPLICATION_JSON));
    assertTrue(client.generate("instructions", "ADR data", RuleGenerationService.schema()).path("rules").isArray());
    server.verify();
  }
  @Test void missingKeyIsLazyAndDoesNotMakeHttpRequests() {
    var unconfigured = new RestGeminiClient(builder.build(), "", "gemini-3.8-flash");
    var error = assertThrows(GenerationException.class, () -> unconfigured.generate("", "", Map.of()));
    assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.status());
    assertTrue(error.getMessage().contains("AKEGP_GEMINI_API_KEY"));
    server.verify();
  }
  @ParameterizedTest @ValueSource(ints = {401, 403, 429, 500, 503, 404})
  void mapsUpstreamErrorsWithoutLeakingBodiesOrKey(int status) {
    server.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.valueOf(status))
        .body("sensitive provider details test-only-key").contentType(MediaType.APPLICATION_JSON));
    var error = assertThrows(GenerationException.class, () -> client.generate("", "", Map.of()));
    assertEquals(status == 429 ? HttpStatus.TOO_MANY_REQUESTS : status == 401 || status == 403
        ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.BAD_GATEWAY, error.status());
    assertFalse(error.getMessage().contains("test-only-key"));
    assertFalse(error.getMessage().contains("sensitive"));
    assertNull(error.getCause());
  }
  @ParameterizedTest @ValueSource(strings = {"not JSON", "[]", "null", "{}", "{\"rules\":[]"})
  void rejectsMalformedProviderEnvelopes(String body) {
    server.expect(requestTo(URL)).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
    assertEquals(HttpStatus.BAD_GATEWAY, assertThrows(GenerationException.class,
        () -> client.generate("", "", Map.of())).status());
  }
  @Test void rejectsInvalidGeneratedJson() {
    server.expect(requestTo(URL)).andRespond(withSuccess(envelope("```json\n{}\n```"), MediaType.APPLICATION_JSON));
    assertThrows(GenerationException.class, () -> client.generate("", "", Map.of()));
  }
  @Test void rejectsTruncatedOrSafetyBlockedResponses() {
    server.expect(requestTo(URL)).andRespond(withSuccess(envelope("{}").replace("STOP", "MAX_TOKENS"), MediaType.APPLICATION_JSON));
    assertThrows(GenerationException.class, () -> client.generate("", "", Map.of()));
  }
  @Test void handlesTimeoutWithoutLeakingDetails() {
    server.expect(requestTo(URL)).andRespond(withException(new SocketTimeoutException("test-only-key")));
    var error = assertThrows(GenerationException.class, () -> client.generate("", "", Map.of()));
    assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.status());
    assertFalse(error.getMessage().contains("test-only-key"));
    assertTrue(error.getMessage().contains("read timeout"));
  }

  @Test void safeDiagnosticsContainTypesCategoryStatusAndDurationOnly() {
    var logger = (Logger) LoggerFactory.getLogger(RestGeminiClient.class);
    var captured = new ListAppender<ILoggingEvent>(); captured.start(); logger.addAppender(captured);
    try {
      server.expect(requestTo(URL)).andRespond(withException(new SocketTimeoutException(
          "Read timed out; test-only-key; complete sensitive ADR; proxy:user:password")));
      assertThrows(GenerationException.class, () -> client.generate("sensitive instructions", "complete sensitive ADR", Map.of()));
      String message = captured.list.getLast().getFormattedMessage();
      assertTrue(message.contains("category=read_timeout"));
      assertTrue(message.contains("exceptionType=org.springframework.web.client.ResourceAccessException"));
      assertTrue(message.contains("java.net.SocketTimeoutException"));
      assertTrue(message.contains("upstreamStatus=unavailable"));
      assertTrue(message.matches(".*durationMs=\\d+.*"));
      for (String secret : List.of("test-only-key", "complete sensitive ADR", "password", "sensitive instructions"))
        assertFalse(message.contains(secret));
      assertNull(captured.list.getLast().getThrowableProxy());
    } finally { logger.detachAppender(captured); captured.stop(); }
  }
  @ParameterizedTest @ValueSource(ints = {400, 401, 429, 503})
  void safeDiagnosticsRecordUpstreamStatusWithoutProviderBody(int status) {
    var logger = (Logger) LoggerFactory.getLogger(RestGeminiClient.class);
    var captured = new ListAppender<ILoggingEvent>(); captured.start(); logger.addAppender(captured);
    try {
      server.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.valueOf(status))
          .body("provider secret test-only-key"));
      assertThrows(GenerationException.class, () -> client.generate("", "", Map.of()));
      String message = captured.list.getLast().getFormattedMessage();
      assertTrue(message.contains("upstreamStatus=" + status));
      assertFalse(message.contains("provider secret"));
      assertFalse(message.contains("test-only-key"));
    } finally { logger.detachAppender(captured); captured.stop(); }
  }
  @Test void successfulDiagnosticsExposeOnlyUsageCountsAndDuration() {
    var logger = (Logger) LoggerFactory.getLogger(RestGeminiClient.class);
    var captured = new ListAppender<ILoggingEvent>(); captured.start(); logger.addAppender(captured);
    try {
      String body = envelope("{\"sensitiveGeneratedData\":\"private\"}");
      var node = (tools.jackson.databind.node.ObjectNode) json.readTree(body);
      node.set("usageMetadata", json.valueToTree(Map.of("promptTokenCount", 45, "candidatesTokenCount", 18, "thoughtsTokenCount", 60)));
      server.expect(requestTo(URL)).andRespond(withSuccess(json.writeValueAsString(node), MediaType.APPLICATION_JSON));
      client.generate("private", "private", Map.of());
      String message = captured.list.getLast().getFormattedMessage();
      assertTrue(message.contains("promptTokens=45, candidateTokens=18, thoughtTokens=60"));
      assertTrue(message.contains("finishReason=STOP"));
      assertFalse(message.contains("sensitiveGeneratedData")); assertFalse(message.contains("private"));
    } finally { logger.detachAppender(captured); captured.stop(); }
  }
  @ParameterizedTest @ValueSource(strings = {"MEDIUM", "HIGH", "low"})
  void reasoningLevelCanBeConfiguredWithoutRemovingSchemaOrTokenBudget(String level) {
    var configured = new RestGeminiClient(builder.build(), "test-only-key", "gemini-3.8-flash", level);
    server.expect(requestTo(URL))
        .andExpect(jsonPath("$.generationConfig.thinkingConfig.thinkingLevel").value(level.toUpperCase(Locale.ROOT)))
        .andExpect(jsonPath("$.generationConfig.responseSchema.properties.rules.type").value("ARRAY"))
        .andExpect(jsonPath("$.generationConfig.maxOutputTokens").value(16384))
        .andRespond(withSuccess(envelope("{\"rules\":[],\"unresolvedConstraints\":[]}"), MediaType.APPLICATION_JSON));
    configured.generate("instructions", "data", RuleGenerationService.schema());
    server.verify();
  }
  @Test void providerDefaultReasoningCanBeUsedForOtherConfigurableModels() {
    var configured = new RestGeminiClient(builder.build(), "test-only-key", "gemini-3.8-flash", "DEFAULT");
    server.expect(requestTo(URL)).andExpect(jsonPath("$.generationConfig.thinkingConfig").doesNotExist())
        .andRespond(withSuccess(envelope("{}"), MediaType.APPLICATION_JSON));
    configured.generate("instructions", "data", Map.of());
    server.verify();
  }
  @Test void invalidReasoningConfigurationFailsBeforeSendingAnything() {
    var configured = new RestGeminiClient(builder.build(), "test-only-key", "gemini-3.8-flash", "OFF");
    assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(GenerationException.class,
        () -> configured.generate("", "", Map.of())).status());
    server.verify();
  }
}
