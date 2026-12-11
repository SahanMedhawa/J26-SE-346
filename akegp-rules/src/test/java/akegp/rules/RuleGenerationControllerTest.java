package akegp.rules;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import akegp.rules.ai.*;
import akegp.rules.api.*;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class RuleGenerationControllerTest {
  final RuleGenerationService service = mock(RuleGenerationService.class);
  final UUID project = UUID.randomUUID(), generation = UUID.randomUUID(), candidate = UUID.randomUUID(), adr = UUID.randomUUID();
  final String base = "/api/rules/projects/" + project + "/rule-generations";
  MockMvc mvc;
  @BeforeEach void setup() {
    mvc = MockMvcBuilders.standaloneSetup(new RuleGenerationController(service))
        .setControllerAdvice(new ProjectRegistrationExceptionHandler()).build();
  }
  @Test void generationRequiresAnAdrAndPreservesApiErrorConvention() throws Exception {
    mvc.perform(post(base).contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isBadRequest());
    verifyNoInteractions(service);
    when(service.generate(project, adr)).thenThrow(new GenerationException(HttpStatus.TOO_MANY_REQUESTS, "Gemini rate limit reached"));
    mvc.perform(post(base).contentType(MediaType.APPLICATION_JSON).content("{\"adrId\":\"" + adr + "\"}"))
        .andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.status").value(429))
        .andExpect(jsonPath("$.message").value("Gemini rate limit reached"));
  }
  String acceptPath() { return base + "/" + generation + "/candidates/" + candidate + "/accept"; }
  @Test void acceptanceRejectsUnknownEnumsBeforeInvokingService() throws Exception {
    mvc.perform(post(acceptPath()).contentType(MediaType.APPLICATION_JSON).content("{\"decision\":\"INVENTED\"}"))
        .andExpect(status().isBadRequest());
    verifyNoInteractions(service);
  }
  @Test void acceptanceUsesRouteIdentifiersAndDoesNotInvokeArchitectConfirmation() throws Exception {
    mvc.perform(post(acceptPath()).contentType(MediaType.APPLICATION_JSON)
        .content("{\"sourceElement\":\"Edited\",\"decision\":\"FORBIDDEN\",\"severity\":\"HIGH\"}"))
        .andExpect(status().isOk());
    verify(service).accept(eq(project), eq(generation), eq(candidate), argThat(rule -> rule.sourceElement().equals("Edited")));
    verifyNoMoreInteractions(service);
  }
  @Test void dismissalUsesOnlyCandidateRouteAndCreatesNothing() throws Exception {
    mvc.perform(delete(base + "/" + generation + "/candidates/" + candidate)).andExpect(status().isNoContent());
    verify(service).dismiss(project, generation, candidate);
    verifyNoMoreInteractions(service);
  }
}
