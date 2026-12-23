package com.sanhua.marketingcost.service.vacuum;

import static com.sanhua.marketingcost.service.vacuum.PlateVacuumCatalog.plain;
import static com.sanhua.marketingcost.util.CostPricingPeriodUtils.BUSINESS_ZONE;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumCatalog.Actor;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumCatalog.Config;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumWorkbook.Field;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class PlateVacuumStore {
  record Stored(PlateVacuumEntry entry, int revision, List<Field> fields) {}

  private final NamedParameterJdbcTemplate db;
  private final ObjectMapper json;

  public PlateVacuumStore(NamedParameterJdbcTemplate db, ObjectMapper json) {
    this.db = db;
    this.json = json;
  }

  List<Config> configs() {
    return db.query("SELECT * FROM lp_plate_vacuum_config ORDER BY config_year DESC", PlateVacuumStore::readConfig);
  }

  Config config(int year, boolean lock) {
    var records = db.query("SELECT * FROM lp_plate_vacuum_config WHERE config_year=:year" + (lock ? " FOR UPDATE" : ""),
        Map.of("year", year), PlateVacuumStore::readConfig);
    return records.isEmpty() ? null : records.getFirst();
  }

  private static Config readConfig(ResultSet rs, int index) throws SQLException {
    return new Config(rs.getInt("config_year"), plain(rs.getBigDecimal("kwh")), plain(rs.getBigDecimal("unit_price")),
        rs.getInt("revision"), rs.getString("updated_by_name"), rs.getObject("updated_at", LocalDateTime.class));
  }

  Config saveConfig(Config previous, int year, String kwh, String price, Actor actor) {
    var now = LocalDateTime.now(BUSINESS_ZONE);
    var params = Map.of("year", year, "kwh", kwh, "price", price, "actor", actor.id(), "name", actor.name(), "at", now);
    if (previous == null) {
      try {
        db.update("""
            INSERT INTO lp_plate_vacuum_config (config_year,kwh,unit_price,updated_by,updated_by_name,updated_at)
            VALUES (:year,:kwh,:price,:actor,:name,:at)
            """, params);
      } catch (DuplicateKeyException e) {
        throw new OptimisticLockingFailureException(year + " 年配置已存在，请刷新后再编辑", e);
      }
    } else {
      db.update("""
          UPDATE lp_plate_vacuum_config SET kwh=:kwh,unit_price=:price,updated_by=:actor,updated_by_name=:name,
          updated_at=:at,revision=revision+1 WHERE config_year=:year
          """, params);
    }
    var current = config(year, false);
    audit("ANNUAL", year, previous, current, actor, "MANUAL", year + " 年用电配置", null);
    return current;
  }

  PlateVacuumEntry find(String model) {
    var values = db.query("SELECT id,model,requires_power,quantity FROM lp_plate_vacuum_model WHERE model=:model",
        Map.of("model", model), (rs, i) -> entry(rs));
    return values.isEmpty() ? null : values.getFirst();
  }

  private static PlateVacuumEntry entry(ResultSet rs) throws SQLException {
    return new PlateVacuumEntry(rs.getLong("id"), rs.getString("model"),
        rs.getBoolean("requires_power"), rs.getObject("quantity", Integer.class));
  }

  private Stored read(ResultSet rs, int index) throws SQLException {
    String content = rs.getString("process_data");
    try {
      return new Stored(entry(rs), rs.getInt("revision"),
          content == null ? List.of() : json.readValue(content, new TypeReference<List<Field>>() {}));
    } catch (JsonProcessingException ex) {
      throw new IllegalStateException("无法读取满炉数表原始工艺数据", ex);
    }
  }

  private static final String FILTER = " WHERE LOCATE(:model,model)>0";

  long count(String keyword) {
    return db.queryForObject("SELECT COUNT(*) FROM lp_plate_vacuum_model" + FILTER,
        Map.of("model", keyword.strip()), Long.class);
  }

  List<Stored> list(String keyword, Integer size, long offset) {
    var params = new MapSqlParameterSource("model", keyword.strip()).addValue("size", size).addValue("offset", offset);
    return db.query("SELECT * FROM lp_plate_vacuum_model" + FILTER + " ORDER BY id"
        + (size == null ? "" : " LIMIT :size OFFSET :offset"), params, this::read);
  }

  Map<String, Stored> lookup(List<String> models, boolean lock) {
    var existing = new HashMap<String, Stored>();
    var sorted = models.stream().sorted().toList();
    for (int i = 0; i < sorted.size(); i += 500) {
      var keys = sorted.subList(i, Math.min(i + 500, sorted.size()));
      var values = db.query("SELECT * FROM lp_plate_vacuum_model WHERE model IN (:keys) ORDER BY model"
          + (lock ? " FOR UPDATE" : ""), Map.of("keys", keys), this::read);
      for (var value : values) existing.put(value.entry().model(), value);
    }
    return existing;
  }

  boolean approve(PlateVacuumEntry entry, Long versionId) {
    if (find(entry.model()) != null) return false;
    var actor = new Actor(null, "技术审批");
    long id;
    try {
      id = insert(entry, List.of(), actor, versionId);
    } catch (DuplicateKeyException concurrent) {
      // 另一笔审批或导入先写入，不能覆盖现行记录。
      return false;
    }
    audit("MODEL", id, null, entry, actor, "TECHNICAL", "技术审批版本 " + versionId, null);
    return true;
  }

  void importLine(Stored before, PlateVacuumEntry next, List<Field> fields, Actor actor, String batch, String reason) {
    long id;
    if (before == null) {
      try {
        id = insert(next, fields, actor, null);
      } catch (DuplicateKeyException e) {
        throw new OptimisticLockingFailureException("该型号已被维护，请重新预览", e);
      }
    } else {
      id = before.entry().id();
      int count = db.getJdbcTemplate().update("""
          UPDATE lp_plate_vacuum_model SET requires_power=?,quantity=?,process_data=?,approved_version_id=NULL,
          revision=revision+1,updated_by=?,updated_by_name=?,updated_at=? WHERE id=? AND revision=?
          """, next.required(), next.quantity(), encode(fields), actor.id(), actor.name(),
          LocalDateTime.now(BUSINESS_ZONE), id, before.revision());
      if (count != 1) throw new OptimisticLockingFailureException("型号数据已更新，请重新预览");
    }
    var current = new Stored(new PlateVacuumEntry(id, next.model(), next.required(), next.quantity()),
        before == null ? 1 : before.revision() + 1, fields);
    audit("MODEL", id, before, current, actor, "EXCEL", reason, batch);
  }

  private long insert(PlateVacuumEntry entry, List<Field> fields, Actor actor, Long approvedVersion) {
    var values = new MapSqlParameterSource("model", entry.model()).addValue("needed", entry.required())
        .addValue("quantity", entry.quantity()).addValue("data", encode(fields)).addValue("version", approvedVersion)
        .addValue("actor", actor.id()).addValue("name", actor.name()).addValue("at", LocalDateTime.now(BUSINESS_ZONE));
    var keys = new GeneratedKeyHolder();
    db.update("""
        INSERT INTO lp_plate_vacuum_model (model,requires_power,quantity,process_data,approved_version_id,
                                         updated_by,updated_by_name,updated_at)
        VALUES (:model,:needed,:quantity,:data,:version,:actor,:name,:at)
        """, values, keys, new String[]{"id"});
    return keys.getKey().longValue();
  }

  private void audit(String type, long id, Object before, Object after, Actor actor, String source,
      String reason, String batch) {
    db.getJdbcTemplate().update("""
        INSERT INTO lp_business_change_log
        (biz_domain,biz_type,biz_id,field_name,field_label,before_value,after_value,change_source,
         change_reason,changed_by,changed_by_name,changed_at,submit_batch_no)
        VALUES ('PLATE_VACUUM',?,?,'vacuum','板换真空炉用电',?,?,?,?,?,?,?,?)
        """, type, id, before == null ? null : encode(before), encode(after), source, reason, actor.id(),
        actor.name(), LocalDateTime.now(BUSINESS_ZONE), batch);
  }

  String encode(Object value) {
    try {
      return json.writeValueAsString(value);
    } catch (JsonProcessingException ex) {
      throw new IllegalStateException("无法保存板换真空炉用电数据", ex);
    }
  }
}
