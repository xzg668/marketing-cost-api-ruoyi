package com.sanhua.marketingcost.service.furnace;

import static com.sanhua.marketingcost.service.furnace.FurnaceQuota.plain;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.namedparam.BeanPropertySqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class FurnaceQuotaStore {
  public record Entry(FurnaceQuota quota, int revision, String updatedByName, LocalDateTime updatedAt) {}
  public record Operator(long id, String name) {}
  public record Change(String source, String reason, String name, LocalDateTime at,
      FurnaceQuota before, FurnaceQuota after) {}
  private record Write(FurnaceQuota value, int revision, Operator actor, LocalDateTime time) {}

  private static final String FIELDS = """
      furnace_type=:value.input.furnaceType, tunnel_kw=:value.input.tunnelKw,
      decomposer_kw=:value.input.decomposerKw, electricity_kwh_day=:value.input.electricityKwhDay,
      electricity_price=:value.input.electricityPrice, adjustment_percent=:value.input.adjustmentPercent,
      ammonia_kg_day=:value.input.ammoniaKgDay, ammonia_price=:value.input.ammoniaPrice,
      shifts_per_day=:value.input.shiftsPerDay, ammonia_code=:value.input.ammoniaCode,
      electricity_code=:value.input.electricityCode, remark=:value.input.remark,
      electricity_day=:value.electricityDay, ammonia_day=:value.ammoniaDay,
      electricity_shift=:value.electricityShift, ammonia_shift=:value.ammoniaShift,
      updated_by=:actor.id, updated_by_name=:actor.name, updated_at=:time
      """;
  private final NamedParameterJdbcTemplate db;
  private final ObjectMapper json;

  public FurnaceQuotaStore(NamedParameterJdbcTemplate db, ObjectMapper json) {
    this.db = db;
    this.json = json;
  }

  public List<Entry> list() {
    return db.query("SELECT * FROM lp_furnace_shift_quota ORDER BY quota_year DESC", FurnaceQuotaStore::entry);
  }

  Entry find(String year, boolean lock) {
    var rows = db.query("SELECT * FROM lp_furnace_shift_quota WHERE quota_year=:year" + (lock ? " FOR UPDATE" : ""),
        Map.of("year", year), FurnaceQuotaStore::entry);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private static Entry entry(ResultSet r, int index) throws SQLException {
    var input = new FurnaceQuota.Input(r.getString("quota_year"), r.getString("furnace_type"),
        plain(r.getBigDecimal("tunnel_kw")), plain(r.getBigDecimal("decomposer_kw")),
        plain(r.getBigDecimal("electricity_kwh_day")), plain(r.getBigDecimal("electricity_price")),
        plain(r.getBigDecimal("adjustment_percent")), plain(r.getBigDecimal("ammonia_kg_day")),
        plain(r.getBigDecimal("ammonia_price")), r.getString("shifts_per_day"), r.getString("ammonia_code"),
        r.getString("electricity_code"), r.getString("remark"));
    var quota = new FurnaceQuota(input, plain(r.getBigDecimal("electricity_day")), plain(r.getBigDecimal("ammonia_day")),
        plain(r.getBigDecimal("electricity_shift")), plain(r.getBigDecimal("ammonia_shift")));
    return new Entry(quota, r.getInt("revision"), r.getString("updated_by_name"), r.getObject("updated_at", LocalDateTime.class));
  }

  void save(Entry previous, FurnaceQuota next, Operator actor, LocalDateTime time, String batch, String reason) {
    var params = new BeanPropertySqlParameterSource(new Write(next, previous == null ? 0 : previous.revision(), actor, time));
    if (previous == null) {
      try {
        db.update("INSERT INTO lp_furnace_shift_quota SET quota_year=:value.input.year, "
            + "created_at=:time, created_by=:actor.id, " + FIELDS, params);
      } catch (DuplicateKeyException ex) {
        throw new OptimisticLockingFailureException(next.input().year() + " 年定额已存在，请直接修改该年度", ex);
      }
    } else {
      int count = db.update("UPDATE lp_furnace_shift_quota SET " + FIELDS
          + ", revision=revision+1 WHERE quota_year=:value.input.year AND revision=:revision", params);
      if (count != 1) throw new OptimisticLockingFailureException("该年度定额已变更，请刷新后重试");
    }
    try {
      db.getJdbcTemplate().update("""
          INSERT INTO lp_business_change_log
          (biz_domain,biz_type,biz_id,field_name,field_label,before_value,after_value,change_source,
           change_reason,changed_by,changed_by_name,changed_at,submit_batch_no)
          VALUES ('FURNACE_SHIFT_QUOTA','ANNUAL',?,'quota','炉焊单班能耗定额',?,?,?,?,?,?,?,?)
          """, next.input().year(), previous == null ? null : json.writeValueAsString(previous.quota()),
          json.writeValueAsString(next), batch == null ? "MANUAL" : "EXCEL", reason, actor.id(), actor.name(), time, batch);
    } catch (JsonProcessingException ex) {
      throw new IllegalStateException("无法保存炉焊定额变更记录", ex);
    }
  }

  public List<Change> history(int year) {
    return db.query("""
        SELECT change_source,change_reason,changed_by_name,changed_at,before_value,after_value
        FROM lp_business_change_log WHERE biz_domain='FURNACE_SHIFT_QUOTA' AND biz_type='ANNUAL'
          AND biz_id=:year ORDER BY id DESC
        """, Map.of("year", year), (r, i) -> new Change(r.getString(1), r.getString(2), r.getString(3),
        r.getObject(4, LocalDateTime.class), snapshot(r.getString(5)), snapshot(r.getString(6))));
  }

  private FurnaceQuota snapshot(String value) {
    try {
      return value == null ? null : json.readValue(value, FurnaceQuota.class);
    } catch (JsonProcessingException ex) {
      throw new IllegalStateException("无法读取炉焊定额变更记录", ex);
    }
  }
}
