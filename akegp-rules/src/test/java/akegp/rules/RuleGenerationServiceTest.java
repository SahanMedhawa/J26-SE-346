package akegp.rules;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import akegp.rules.ai.*;
import akegp.rules.api.*;
import akegp.rules.domain.*;
import akegp.rules.repository.*;
import akegp.rules.service.*;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.json.JsonMapper;

class RuleGenerationServiceTest {
  final GeminiClient gemini = mock(GeminiClient.class);
  final CandidateRuleWriter writer = mock(CandidateRuleWriter.class);
  final ProjectRegistrationService projects = new ProjectRegistrationServiceImpl(new InMemoryProjectRepository());
  final ADRService adrs = new ADRServiceImpl(new InMemoryADRRepository(), projects, new TestReadableIdRepository());
  final InMemoryRuleRepository repository = new InMemoryRuleRepository();
  final RuleService rules = new RuleServiceImpl(repository, projects, adrs, new TestReadableIdRepository());
  final JsonMapper json = JsonMapper.builder().build();
  ValidatorFactory validators;
  RuleGenerationService service;
  UUID project;
  ArchitectureDecisionRecord adr;
  static final String DECISION = "PatientService, DoctorService, and AdminService must not directly access AppointmentDB. "
      + "Appointment and queue information must be accessed through the interfaces provided by AppointmentService.";

  @BeforeEach void setup() {
    validators = Validation.buildDefaultValidatorFactory();
    service = new RuleGenerationService(gemini, adrs, projects, writer, validators.getValidator());
    project = projects.register(new ProjectRegistrationRequest("Project", null,
        "https://github.com/example/" + UUID.randomUUID(), Set.of(ArchitectureStyle.MICROSERVICES))).id();
    adr = adrs.create(project, new CreateADRRequest(null, "Boundaries", ADRStatus.ACCEPTED,
        "Supporting context", DECISION, "Consequences"));
    when(writer.save(any(), any(), anyInt(), any())).thenAnswer(call -> rules.create(call.getArgument(0), call.getArgument(3)));
  }
  @AfterEach void close() { validators.close(); }

  Map<String, Object> rule(String source) {
    return new LinkedHashMap<>(Map.of(
        "sourceElement", source, "sourceElementType", "SERVICE",
        "relationshipType", "DIRECT_DATABASE_ACCESS", "targetElement", "AppointmentDB",
        "targetElementType", "DATABASE", "decision", "FORBIDDEN", "severity", "HIGH",
        "description", "Prevent direct database access.", "severityJustification", "Protect data ownership.",
        "supportingDecisionText", DECISION.substring(0, DECISION.indexOf('.') + 1)));
  }
  void response(List<Map<String, Object>> candidates, List<?> unresolved) {
    doReturn(json.valueToTree(Map.of("rules", candidates, "unresolvedConstraints", unresolved)))
        .when(gemini).generate(anyString(), anyString(), anyMap());
  }
  RuleGenerationService.Generation generate() { return service.generate(project, adr.id()); }

  @Test void singleRuleUsesBackendContextAndDoesNotSave() {
    response(List.of(rule("PatientService")), List.of());
    var result = generate();
    assertEquals(adr, result.adr());
    assertEquals(project, result.projectId());
    assertEquals(1, result.rules().size());
    assertEquals("PENDING", result.rules().getFirst().status());
    assertTrue(rules.findAll(project).isEmpty());
    verify(gemini).generate(contains("PRIMARY"), argThat(data -> data.contains("MICROSERVICES")
        && data.contains(adr.adrId()) && data.contains("Supporting context")
        && !data.contains(adr.id().toString()) && !data.contains(project.toString())), anyMap());
    verifyNoInteractions(writer);
  }
  @Test void multipleSourcesStayIndependentAndConditionalConstraintIsUnresolved() {
    var unresolved = List.of(Map.of("text", DECISION.substring(DECISION.indexOf('.') + 2),
        "explanation", "Conditional access path cannot be represented as an unconditional call."));
    response(List.of(rule("PatientService"), rule("DoctorService"), rule("AdminService")), unresolved);
    var result = generate();
    assertEquals(List.of("PatientService", "DoctorService", "AdminService"),
        result.rules().stream().map(c -> c.rule().sourceElement()).toList());
    assertTrue(result.rules().stream().allMatch(c -> c.rule().decision() == RuleDecision.FORBIDDEN));
    assertEquals(1, result.unresolvedConstraints().size());
    assertTrue(RuleGenerationService.instructions().contains("unconditional REQUIRED CALLS"));
  }
  @Test void layeredArchitectureAndDynamicEnumsAreProvided() {
    projects.update(project, new ProjectUpdateRequest("Project", "", "https://github.com/example/layered",
        Set.of(ArchitectureStyle.LAYERED)));
    var candidate = rule("PatientController");
    candidate.put("sourceElementType", "CONTROLLER"); candidate.put("targetElementType", "REPOSITORY");
    candidate.put("targetElement", "AppointmentRepository"); candidate.put("relationshipType", "DEPENDS_ON");
    response(List.of(candidate), List.of());
    assertEquals(Set.of(ArchitectureStyle.LAYERED), generate().architectureStyles());
    String schema = json.writeValueAsString(RuleGenerationService.schema());
    for (var value : ArchitectureElementType.values()) assertTrue(schema.contains(value.name()));
    for (var value : RelationshipType.values()) assertTrue(schema.contains(value.name()));
    for (var value : RuleDecision.values()) assertTrue(schema.contains(value.name()));
    for (var value : RuleSeverity.values()) assertTrue(schema.contains(value.name()));
    verify(gemini).generate(anyString(), contains("LAYERED"), anyMap());
  }
  @Test void paymentServiceAdrKeepsItsTwoProhibitionsAndCompleteSupportingContext() {
    String first = "DoctorService must not call PaymentService, as doctor profile management and availability operations should remain independent of payment processing.";
    String second = "Similarly, NotificationService must not call PaymentService directly, since notification delivery should rely on information supplied by the initiating service rather than independently retrieving payment information.";
    String consequences = "Payment-related notifications must be initiated through an approved integration mechanism.";
    adr = adrs.update(project, adr.id(), new UpdateADRRequest(null,
        "Restrict Unnecessary Dependencies on PaymentService", adr.status(), adr.context(),
        first + " " + second, consequences, adr.version()));
    var doctor = rule("DoctorService"); var notification = rule("NotificationService");
    for (var candidate : List.of(doctor, notification)) {
      candidate.put("relationshipType", "CALLS"); candidate.put("targetElement", "PaymentService");
      candidate.put("targetElementType", "SERVICE"); candidate.put("severity", "MEDIUM");
    }
    doctor.put("supportingDecisionText", first); notification.put("supportingDecisionText", second);
    response(List.of(doctor, notification), List.of());
    var result = generate();
    assertEquals(2, result.rules().size());
    assertEquals(List.of("DoctorService", "NotificationService"), result.rules().stream().map(c -> c.rule().sourceElement()).toList());
    assertTrue(result.rules().stream().allMatch(c -> c.rule().decision() == RuleDecision.FORBIDDEN
        && c.rule().relationshipType() == RelationshipType.CALLS && c.rule().targetElement().equals("PaymentService")));
    var input = org.mockito.ArgumentCaptor.forClass(String.class);
    verify(gemini).generate(anyString(), input.capture(), anyMap());
    var payload = json.readTree(input.getValue()).path("adr");
    assertEquals(adr.decision(), payload.path("decision").asString());
    assertEquals(consequences, payload.path("supportingContext").path("consequences").asString());
    assertEquals(adr.context(), payload.path("supportingContext").path("context").asString());
    assertEquals(adr.version(), payload.path("version").asInt());
    assertFalse(payload.has("id")); assertFalse(payload.has("projectId"));
    assertFalse(payload.has("createdAt")); assertFalse(payload.has("updatedAt"));
    assertTrue(rules.findAll(project).isEmpty()); verifyNoInteractions(writer);
  }
  @Test void emptyAndAmbiguousOnlyResponsesAreValid() {
    response(List.of(), List.of(Map.of("text", "Use suitable boundaries", "explanation", "Ambiguous")));
    assertTrue(generate().rules().isEmpty());
    assertEquals(1, generate().unresolvedConstraints().size());
  }
  @ParameterizedTest @ValueSource(strings = {"sourceElementType", "relationshipType", "targetElementType", "decision", "severity"})
  void rejectsInvalidEnums(String field) {
    var candidate = rule("PatientService"); candidate.put(field, "INVENTED");
    response(List.of(candidate), List.of());
    assertEquals(HttpStatus.BAD_GATEWAY, assertThrows(GenerationException.class, this::generate).status());
  }
  @ParameterizedTest @ValueSource(strings = {"sourceElement", "description", "severityJustification", "supportingDecisionText"})
  void rejectsMissingRequiredFields(String field) {
    var candidate = rule("PatientService"); candidate.remove(field);
    response(List.of(candidate), List.of());
    assertThrows(GenerationException.class, this::generate);
  }
  @Test void rejectsWrongStructureAndInventedEvidence() {
    when(gemini.generate(anyString(), anyString(), anyMap())).thenReturn(json.readTree("{\"rules\":null}"));
    assertThrows(GenerationException.class, this::generate);
    var candidate = rule("PatientService"); candidate.put("supportingDecisionText", "Invented constraint");
    response(List.of(candidate), List.of());
    assertThrows(GenerationException.class, this::generate);
  }
  @Test void insufficientSeverityMustBeEditedBeforeAcceptance() {
    var candidate = rule("PatientService"); candidate.put("severity", null);
    response(List.of(candidate), List.of());
    var result = generate(); var c = result.rules().getFirst();
    assertNull(c.rule().severity());
    assertThrows(GenerationException.class, () -> service.accept(project, result.generationId(), c.candidateId(), c.rule()));
    var edited = edit(c.rule(), "EditedService", RuleSeverity.MEDIUM);
    var saved = service.accept(project, result.generationId(), c.candidateId(), edited);
    assertEquals("EditedService", saved.sourceElement());
    assertEquals(RuleSeverity.MEDIUM, saved.severity());
    assertEquals(adr.id(), saved.adrId());
    assertEquals("R-001", saved.ruleId());
  }
  @Test void dismissalDoesNotSaveOrAffectOtherCandidates() {
    response(List.of(rule("PatientService"), rule("DoctorService")), List.of());
    var result = generate(); var c = result.rules().getFirst();
    service.dismiss(project, result.generationId(), c.candidateId());
    service.dismiss(project, result.generationId(), c.candidateId());
    assertThrows(GenerationException.class, () -> service.accept(project, result.generationId(), c.candidateId(), c.rule()));
    assertEquals("PENDING", generate().rules().get(1).status());
    assertTrue(rules.findAll(project).isEmpty()); verifyNoInteractions(writer);
  }
  @Test void changedAdrRequiresNewGenerationAndReview() {
    response(List.of(rule("PatientService")), List.of()); var result = generate(); var c = result.rules().getFirst();
    adr = adrs.update(project, adr.id(), new UpdateADRRequest(null, "Changed title", adr.status(),
        adr.context(), adr.decision(), adr.consequences(), adr.version()));
    assertEquals(HttpStatus.CONFLICT, assertThrows(GenerationException.class,
        () -> service.accept(project, result.generationId(), c.candidateId(), c.rule())).status());
    assertNotEquals(result.generationId(), generate().generationId()); verifyNoInteractions(writer);
  }
  @Test void concurrentGenerationAndAcceptanceAreIdempotent() throws Exception {
    response(List.of(rule("PatientService"), rule("PatientService")), List.of());
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var futures = new ArrayList<Future<RuleGenerationService.Generation>>();
      for (int i = 0; i < 12; i++) futures.add(pool.submit(this::generate));
      var result = futures.getFirst().get(10, TimeUnit.SECONDS); var c = result.rules().getFirst();
      for (var future : futures) assertEquals(result.generationId(), future.get().generationId());
      assertEquals(1, result.rules().size());
      List<Future<RuleResponse>> saves = new ArrayList<>();
      for (int i = 0; i < 12; i++) saves.add(pool.submit(() -> service.accept(project, result.generationId(), c.candidateId(), c.rule())));
      var saved = saves.getFirst().get(10, TimeUnit.SECONDS);
      for (var save : saves) assertEquals(saved.id(), save.get().id());
      assertEquals(1, rules.findAll(project).size());
      verify(writer, times(1)).save(any(), any(), anyInt(), any());
      verify(gemini, times(1)).generate(anyString(), anyString(), anyMap());
    }
  }
  @Test void failuresRemainRetryable() {
    when(gemini.generate(anyString(), anyString(), anyMap())).thenThrow(new GenerationException(HttpStatus.SERVICE_UNAVAILABLE, "Unavailable"));
    assertThrows(GenerationException.class, this::generate);
    response(List.of(rule("PatientService")), List.of()); var result = generate(); var c = result.rules().getFirst();
    doThrow(new IllegalStateException("Rollback")).when(writer).save(any(), any(), anyInt(), any());
    assertThrows(IllegalStateException.class, () -> service.accept(project, result.generationId(), c.candidateId(), c.rule()));
    assertEquals("PENDING", generate().rules().getFirst().status());
    assertTrue(rules.findAll(project).isEmpty());
  }
  @Test void rejectsWrongProjectAndCandidateIdentifiers() {
    response(List.of(rule("PatientService")), List.of()); var result = generate(); var c = result.rules().getFirst();
    assertThrows(ProjectNotFoundException.class, () -> service.accept(UUID.randomUUID(), result.generationId(), c.candidateId(), c.rule()));
    assertThrows(GenerationException.class, () -> service.accept(project, result.generationId(), UUID.randomUUID(), c.rule()));
    verifyNoInteractions(writer);
  }
  @Test void acceptedAndManualRulesHaveIdenticalInitialAssuranceAndNeitherIsExported() {
    response(List.of(rule("PatientService")), List.of()); var result = generate(); var c = result.rules().getFirst();
    var accepted = service.accept(project, result.generationId(), c.candidateId(), c.rule());
    var manual = rules.create(project, c.rule().creation(adr.id()));
    var assurance = new TestRuleAssuranceRepository();
    var mappings = mock(ImplementationMappingRepository.class);
    when(mappings.findByRule(any())).thenReturn(List.of());
    var evidence = new RuleEvidenceService(projects, repository, adrs, mappings, assurance);
    var catalogue = new akegp.rules.validation.ArvmCatalogue();
    var structural = new StoredStructuralValidationService(new akegp.rules.validation.RuleStructureValidationService(
        repository, projects, adrs, validators.getValidator(), catalogue), evidence, assurance, catalogue);
    var reviews = new ArchitectReviewService(evidence, structural, assurance);
    for (var rule : List.of(accepted, manual)) {
      assertEquals(akegp.rules.validation.StructuralValidationStatus.NOT_VALIDATED, structural.find(project, rule.id()).status());
      assertEquals(ArchitectReviewStatus.PENDING, reviews.find(project, rule.id()).reviewStatus());
      assertFalse(reviews.find(project, rule.id()).confirmationEligible());
      assertTrue(reviews.history(project, rule.id()).isEmpty());
    }
    assertTrue(assurance.validations.isEmpty());
    assertTrue(assurance.history.isEmpty());
    assertTrue(new RuleExportService(projects, repository, evidence, reviews).export(project).rules().isEmpty());
  }
  static GeneratedRule edit(GeneratedRule c, String source, RuleSeverity severity) {
    return new GeneratedRule(source, c.sourceElementType(), c.relationshipType(), c.targetElement(), c.targetElementType(),
        c.decision(), severity, c.description(), c.severityJustification(), c.supportingDecisionText());
  }
}
