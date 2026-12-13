package akegp.rules.ai;

import org.springframework.http.HttpStatus;

/** Sanitized failures: never include provider bodies, credentials or request headers. */
public class GenerationException extends RuntimeException {
  private final HttpStatus status;
  public GenerationException(HttpStatus status, String message) {
    super(message);
    this.status = status;
  }
  public HttpStatus status() { return status; }
  public static GenerationException stale() {
    return new GenerationException(HttpStatus.CONFLICT,
        "The ADR changed after generation. Generate and review candidates again before saving.");
  }
  public static GenerationException invalid() {
    return new GenerationException(HttpStatus.BAD_GATEWAY,
        "Gemini returned an invalid or incomplete response. Please retry generation.");
  }
}
