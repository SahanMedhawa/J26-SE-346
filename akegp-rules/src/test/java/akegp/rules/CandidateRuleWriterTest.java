package akegp.rules;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import akegp.rules.ai.*;
import akegp.rules.api.CreateRuleRequest;
import akegp.rules.service.RuleService;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class CandidateRuleWriterTest {
  final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  final RuleService rules = mock(RuleService.class);
  final CandidateRuleWriter writer = new CandidateRuleWriter(jdbc, rules);
  final UUID project = UUID.randomUUID(), adr = UUID.randomUUID();
  final CreateRuleRequest request = ReadableIdServiceTest.ruleRequest(adr);

  @Test void locksAdrUntilRuleCreationTransactionCompletes() {
    when(jdbc.query(contains("FOR SHARE"), any(RowMapper.class), eq(project), eq(adr))).thenReturn(List.of(3));
    writer.save(project, adr, 3, request);
    var order = inOrder(jdbc, rules);
    order.verify(jdbc).query(contains("FOR SHARE"), any(RowMapper.class), eq(project), eq(adr));
    order.verify(rules).create(project, request);
  }
  @Test void refusesChangedOrDeletedAdrBeforeCreatingRule() {
    when(jdbc.query(anyString(), any(RowMapper.class), eq(project), eq(adr))).thenReturn(List.of(4), List.of());
    assertThrows(GenerationException.class, () -> writer.save(project, adr, 3, request));
    assertThrows(GenerationException.class, () -> writer.save(project, adr, 3, request));
    verifyNoInteractions(rules);
  }
}
