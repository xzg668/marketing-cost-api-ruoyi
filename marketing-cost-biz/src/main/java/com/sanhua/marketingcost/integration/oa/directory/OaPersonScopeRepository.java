package com.sanhua.marketingcost.integration.oa.directory;

import java.util.HashSet;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 仅保存增选的 OA 部门 ID。范围与人员共用事务，拉取 OA 时不占用数据库锁。 */
@Repository
public class OaPersonScopeRepository {
  public static final String DICT_TYPE = "oa_person_sync_scope";
  private static final String OWNER = "OA 人员同步范围配置";

  public static boolean isScopeType(String value) {
    return value != null && DICT_TYPE.equalsIgnoreCase(value.trim());
  }

  public record Saved(String id, String name) {}

  private final JdbcTemplate jdbc;
  private final OaPersonDirectoryProperties properties;
  private final OaPersonDirectoryRepository directory;

  public OaPersonScopeRepository(JdbcTemplate jdbc, OaPersonDirectoryProperties properties,
      OaPersonDirectoryRepository directory) {
    this.jdbc = jdbc;
    this.properties = properties;
    this.directory = directory;
  }

  private String source() {
    String system = properties.getSourceSystem();
    return system.length() + ":" + system + "/" + properties.getEnvironment();
  }

  public List<Saved> saved() {
    return jdbc.query("""
        SELECT dict_value,dict_label FROM sys_dict_data
         WHERE dict_type=? AND remark=? AND deleted=0 AND status='0' ORDER BY dict_code
        """, (row, index) -> new Saved(row.getString(1), row.getString(2)), DICT_TYPE, source());
  }

  private void lockScope(List<Saved> expected) {
    // 同一事务在写入前重新核对。旧实例先拉到的快照不能覆盖另一实例刚保存的范围。
    jdbc.update("""
        INSERT INTO sys_dict_type (dict_name,dict_type,remark) VALUES(?,?,?)
        ON DUPLICATE KEY UPDATE dict_id=dict_id
        """, OWNER, DICT_TYPE, OWNER);
    String owner = jdbc.queryForObject("""
        SELECT remark FROM sys_dict_type WHERE dict_type=? AND deleted=0 AND status='0' FOR UPDATE
        """, String.class, DICT_TYPE);
    if (!OWNER.equals(owner) || !saved().equals(expected))
      throw new OaPersonDirectoryException("OA 人员同步范围已变化，请刷新后重试");
  }

  @Transactional
  public OaPersonDirectoryRepository.SyncResult append(List<Saved> expected,
      List<OaOrganizationTree.Department> additions, OaDirectorySnapshot snapshot) {
    if (additions.isEmpty()) throw new OaPersonDirectoryException("请勾选需要新增的部门");
    lockScope(expected);
    for (var department : additions) {
      jdbc.update("""
          INSERT INTO sys_dict_data (dict_type,dict_value,dict_label,remark) VALUES(?,?,?,?)
          """, DICT_TYPE, department.id(), department.name(), source());
    }
    return directory.append(snapshot);
  }

  @Transactional
  public OaPersonDirectoryRepository.SyncResult replace(List<Saved> expected, OaDirectorySnapshot snapshot) {
    lockScope(expected);
    // 日常同步仍处理离职和调动，但整个已有人部门意外消失时保留上次完整名单。
    var missing = new HashSet<String>();
    for (String ids : jdbc.queryForList("""
        SELECT DISTINCT target_department_ids FROM lp_oa_person_directory
         WHERE source_system=? AND environment=? AND active_flag=1
        """, String.class, properties.getSourceSystem(), properties.getEnvironment())) {
      if (ids != null && !ids.isBlank()) missing.addAll(List.of(ids.split("；")));
    }
    for (var person : snapshot.people()) missing.removeAll(person.targetDepartmentIds());
    if (!missing.isEmpty()) throw new OaPersonDirectoryException("本次未返回原有部门人员，已保留原名单");
    return directory.replace(snapshot);
  }
}
