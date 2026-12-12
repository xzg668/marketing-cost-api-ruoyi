package com.sanhua.marketingcost.service.electronicdrawing;

import java.util.List;
import java.util.Locale;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class DrawingMatchRules {
  private final JdbcTemplate jdbc;

  public DrawingMatchRules(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public record Rule(long id, String organization, String suffix, int priority, boolean enabled, long revision) {}

  public List<Rule> list() {
    return jdbc.query("""
        SELECT id, organization_code, suffix, priority, enabled, revision
        FROM lp_drawing_match_rule ORDER BY organization_code, priority
        """, (row, index) -> new Rule(row.getLong("id"), row.getString("organization_code"),
        row.getString("suffix"), row.getInt("priority"), row.getBoolean("enabled"), row.getLong("revision")));
  }

  public List<String> enabledSuffixes(String organization) {
    return jdbc.queryForList("""
        SELECT suffix FROM lp_drawing_match_rule
        WHERE organization_code=? AND enabled=1 ORDER BY priority
        """, String.class, organization);
  }

  public void insert(Rule rule) {
    jdbc.update("""
        INSERT INTO lp_drawing_match_rule (organization_code, suffix, priority, enabled)
        VALUES (?, ?, ?, ?)
        """, rule.organization(), rule.suffix(), rule.priority(), rule.enabled());
  }

  public void update(Rule rule) {
    int changed = jdbc.update("""
        UPDATE lp_drawing_match_rule SET organization_code=?, suffix=?, priority=?, enabled=?, revision=revision+1
        WHERE id=? AND revision=?
        """, rule.organization(), rule.suffix(), rule.priority(), rule.enabled(), rule.id(), rule.revision());
    if (changed != 1) throw new IllegalArgumentException("规则已被修改，请刷新后再编辑");
  }

  public static String normalizeSuffix(String input) {
    String suffix = input.trim().toUpperCase(Locale.ROOT).replace('（', '(').replace('）', ')');
    if (suffix.startsWith("(") && suffix.endsWith(")")) {
      suffix = suffix.substring(1, suffix.length() - 1).trim();
    } else if (suffix.length() > 1 && (suffix.startsWith("-") || suffix.startsWith("_"))
        && !suffix.substring(1).isBlank() && !suffix.contains("(") && !suffix.contains(")")) {
      return suffix;
    }
    if (suffix.isBlank() || suffix.equals("-") || suffix.equals("_") || suffix.contains("(") || suffix.contains(")")) {
      throw new IllegalArgumentException("请填写完整后缀，例如商用专用或 -YZ5");
    }
    return "(" + suffix + ")";
  }
}
