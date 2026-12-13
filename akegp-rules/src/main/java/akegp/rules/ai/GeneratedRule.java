package akegp.rules.ai;

import akegp.rules.api.CreateRuleRequest;
import akegp.rules.domain.*;
import java.util.UUID;

public record GeneratedRule(
    String sourceElement, ArchitectureElementType sourceElementType,
    RelationshipType relationshipType, String targetElement,
    ArchitectureElementType targetElementType, RuleDecision decision,
    RuleSeverity severity, String description,
    String severityJustification, String supportingDecisionText) {
  public CreateRuleRequest creation(UUID adrId) {
    return new CreateRuleRequest(null, adrId, sourceElement, sourceElementType,
        relationshipType, targetElement, targetElementType, decision, description, severity);
  }
}
