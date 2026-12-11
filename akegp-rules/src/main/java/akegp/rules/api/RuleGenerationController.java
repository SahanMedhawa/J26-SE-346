package akegp.rules.api;

import akegp.rules.ai.*;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/rules/projects/{projectId}/rule-generations")
public class RuleGenerationController {
  private final RuleGenerationService service;
  public RuleGenerationController(RuleGenerationService service) { this.service = service; }
  public record GenerateRequest(@jakarta.validation.constraints.NotNull UUID adrId) {}
  @PostMapping
  public RuleGenerationService.Generation generate(@PathVariable("projectId") UUID project,
      @jakarta.validation.Valid @RequestBody GenerateRequest request) {
    return service.generate(project, request.adrId());
  }
  @PostMapping("/{generationId}/candidates/{candidateId}/accept")
  public RuleResponse accept(@PathVariable("projectId") UUID project,
      @PathVariable("generationId") UUID generation, @PathVariable("candidateId") UUID candidate,
      @RequestBody GeneratedRule request) {
    return service.accept(project, generation, candidate, request);
  }
  @DeleteMapping("/{generationId}/candidates/{candidateId}")
  public ResponseEntity<Void> dismiss(@PathVariable("projectId") UUID project,
      @PathVariable("generationId") UUID generation, @PathVariable("candidateId") UUID candidate) {
    service.dismiss(project, generation, candidate);
    return ResponseEntity.noContent().build();
  }
  @ExceptionHandler(GenerationException.class)
  public ResponseEntity<ApiError> failure(GenerationException exception) {
    var status = exception.status();
    return ResponseEntity.status(status).body(new ApiError(Instant.now(), status.value(),
        status.getReasonPhrase(), exception.getMessage(), Map.of()));
  }
}
