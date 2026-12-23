package com.sanhua.marketingcost.service.quotefinal;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 维护 OA 事业部与内部账号的关系。展示、保存和实际分派都核实账号和核算权限。 */
@Service
public class DivisionQuoters {
  public record Account(long userId, String name, String employeeNo) {}
  public record Entry(long id, String division, Long userId, String name, String employeeNo,
      boolean enabled, long revision, String updatedBy, LocalDateTime updatedAt) {}
  public record Directory(List<Entry> entries, List<Account> candidates) {}
  public record Edit(String division, Long userId, Boolean enabled, Long revision) {}

  private final JdbcTemplate jdbc;

  public DivisionQuoters(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public Directory directory(String unit) {
    var entries = jdbc.query("""
        SELECT q.*,COALESCE(NULLIF(u.nick_name,''),u.user_name) person,u.employee_no
        FROM lp_quote_division_quoter q LEFT JOIN sys_user u
          ON u.user_id=q.quoter_user_id AND u.business_unit_type=? AND u.del_flag='0'
        WHERE q.business_unit_type=? ORDER BY q.id
        """, (r,n) -> new Entry(r.getLong("id"),r.getString("division_name"),
            r.getObject("quoter_user_id",Long.class),r.getString("person"),r.getString("employee_no"),
            r.getBoolean("enabled"),r.getLong("revision"),r.getString("updated_by"),
            r.getObject("updated_at",LocalDateTime.class)), unit,unit);
    return new Directory(entries, candidates(unit));
  }

  private List<Account> candidates(String unit) {
    return jdbc.query("""
        SELECT u.user_id,COALESCE(NULLIF(u.nick_name,''),u.user_name) person,TRIM(u.employee_no) employee_no
        FROM sys_user u WHERE u.business_unit_type=? AND u.status='0' AND u.del_flag='0'
          AND TRIM(u.employee_no) REGEXP '^[A-Za-z0-9._-]{1,64}$'
          AND EXISTS (SELECT 1 FROM sys_user_role ur JOIN sys_role r ON r.role_id=ur.role_id
            JOIN sys_role_menu rm ON rm.role_id=r.role_id JOIN sys_menu m ON m.menu_id=rm.menu_id
            WHERE ur.user_id=u.user_id AND r.status='0' AND r.del_flag='0'
              AND m.status='0' AND m.perms='ingest:quote:cost-run:execute')
        ORDER BY person,u.user_id
        """, (r,n) -> new Account(r.getLong("user_id"),r.getString("person"),r.getString("employee_no")),unit);
  }

  Map<String,Account> active(String unit) {
    var directory = directory(unit);
    var accounts = directory.candidates().stream().collect(Collectors.toMap(Account::userId, Function.identity()));
    return directory.entries().stream()
        .filter(e -> e.enabled() && accounts.containsKey(e.userId()))
        .collect(Collectors.toMap(Entry::division, e -> accounts.get(e.userId())));
  }

  @Transactional
  public void save(String unit, Long id, Edit edit, String operator) {
    String division = edit.division() == null ? "" : edit.division().strip();
    if (division.isEmpty() || division.length() > 128 || !DivisionHandoff.divisions(division).equals(List.of(division))) {
      throw new IllegalArgumentException("请填写一个完整的 OA 事业部名称");
    }
    if (edit.enabled() == null) throw new IllegalArgumentException("请选择启用状态");
    if (edit.enabled() && candidates(unit).stream().noneMatch(a -> Long.valueOf(a.userId()).equals(edit.userId()))) {
      throw new IllegalArgumentException("请选择本业务单元内已启用、有工号和核算权限的报价员");
    }
    try {
      if (id == null) {
        if (edit.userId() == null || !edit.enabled()) throw new IllegalArgumentException("新增时请选择有效报价员");
        jdbc.update("""
            INSERT INTO lp_quote_division_quoter
              (business_unit_type,division_name,quoter_user_id,enabled,created_by,updated_by)
            VALUES (?,?,?,1,?,?)
            """,unit,division,edit.userId(),operator,operator);
      } else {
        int changed = jdbc.update("""
            UPDATE lp_quote_division_quoter SET division_name=?,
                quoter_user_id=IF(?, ?, quoter_user_id),enabled=?,revision=revision+1,updated_by=?
            WHERE id=? AND business_unit_type=? AND revision=?
            """, division,edit.enabled(),edit.userId(),edit.enabled(),operator,id,unit,edit.revision());
        if (changed != 1) throw new IllegalArgumentException("配置已变化，请刷新后再修改");
      }
    } catch (DuplicateKeyException duplicate) {
      throw new IllegalArgumentException("该事业部已有配置，请修改原记录");
    }
  }
}
