package akegp.rules.ai;

import akegp.rules.api.CreateRuleRequest;
import akegp.rules.api.RuleResponse;
import akegp.rules.service.RuleService;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CandidateRuleWriter {
  private final JdbcTemplate jdbc;
  private final RuleService rules;
  public CandidateRuleWriter(@Qualifier("rulesJdbcTemplate") JdbcTemplate jdbc, RuleService rules) {
    this.jdbc = jdbc;
    this.rules = rules;
  }

  @Transactional("rulesTransactionManager")
  public RuleResponse save(UUID project, UUID adr, int version, CreateRuleRequest request) {
    // Hold the ADR revision through the insert/commit, including concurrent ADR edits/deletion.
    var versions = jdbc.query("SELECT version FROM adrs WHERE project_id = ? AND id = ? FOR SHARE",
        (rs, row) -> rs.getInt(1), project, adr);
    if (versions.size() != 1 || versions.getFirst() != version) throw GenerationException.stale();
    return rules.create(project, request);
  }
}
