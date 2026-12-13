package akegp.rules.ai;

import java.util.Map;
import tools.jackson.databind.JsonNode;

/** Reusable structured generation boundary; callers own their prompts and schemas. */
public interface GeminiClient {
  JsonNode generate(String instructions, String data, Map<String, Object> schema);
}
