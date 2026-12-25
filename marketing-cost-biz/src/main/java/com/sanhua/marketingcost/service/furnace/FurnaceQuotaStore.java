package com.sanhua.marketingcost.service.furnace;

import static com.sanhua.marketingcost.service.furnace.FurnaceQuota.plain;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.FurnaceType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.YearMonth;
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
  private record Write(FurnaceQuota value, int revision, Operator actor, LocalDateTime time, String type) {}

  private static final String FIELDS = """
      ammonia_shift=:value.ammoniaShift, electricity_shift=:value.electricityShift,
      uplift_percent=:value.upliftPercent, remark=:value.remark,
      updated_by=:actor.id, updated_by_name=:actor.name, updated_at=:time
      """;
  private final NamedParameterJdbcTemplate db;
  private final ObjectMapper json;

  public FurnaceQuotaStore(NamedParameterJdbcTemplate db, ObjectMapper json) {
    this.db = db;
    this.json = json;
  }

  public List<Entry> list(FurnaceType type) {
    return db.query("""
        SELECT * FROM lp_furnace_shift_quota WHERE furnace_type=:type AND effective_month>0
        ORDER BY quota_year DESC, effective_month DESC
        """, Map.of("type", type.name()), FurnaceQuotaStore::entry);
  }

  // 同一年度只能向前找最近的生效月。没有定额时不得借其他炉型或上一年的费用。
  Entry effective(FurnaceType type, YearMonth period, boolean lock) {
    return lookup(type, period, false, lock);
  }

  Entry find(FurnaceQuota quota, boolean lock) {
    return lookup(quota.furnaceType(), quota.start(), true, lock);
  }

  private Entry lookup(FurnaceType type, YearMonth month, boolean exact, boolean lock) {
    var sql = """
        SELECT * FROM lp_furnace_shift_quota WHERE quota_year=:year AND furnace_type=:type
        AND effective_month>0 AND effective_month
        """ + (exact ? "=" : "<=") + " :month ORDER BY effective_month DESC LIMIT 1" + (lock ? " FOR UPDATE" : "");
    var rows = db.query(sql, Map.of("type", type.name(), "year", month.getYear(), "month", month.getMonthValue()),
        FurnaceQuotaStore::entry);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private static Entry entry(ResultSet r, int index) throws SQLException {
    var quota = new FurnaceQuota(r.getString("quota_year"), FurnaceType.valueOf(r.getString("furnace_type")),
        r.getInt("effective_month"), plain(r.getBigDecimal("ammonia_shift")), plain(r.getBigDecimal("electricity_shift")),
        plain(r.getBigDecimal("uplift_percent")), r.getString("remark"));
    return new Entry(quota, r.getInt("revision"), r.getString("updated_by_name"), r.getObject("updated_at", LocalDateTime.class));
  }

  void save(Entry previous, FurnaceQuota next, Operator actor, LocalDateTime time, String batch, String reason) {
    var params = new BeanPropertySqlParameterSource(new Write(next, previous == null ? 0 : previous.revision(), actor, time, next.furnaceType().name()));
    if (previous == null) {
      try {
        db.update("INSERT INTO lp_furnace_shift_quota SET quota_year=:value.year, furnace_type=:type, effective_month=:value.effectiveMonth, "
            + "created_at=:time, created_by=:actor.id, " + FIELDS, params);
      } catch (DuplicateKeyException ex) {
        throw new OptimisticLockingFailureException(next.furnaceType().label() + " " + next.start() + " 已有定额，请刷新并修改原记录", ex);
      }
    } else {
      int count = db.update("UPDATE lp_furnace_shift_quota SET " + FIELDS
          + ", revision=revision+1 WHERE quota_year=:value.year AND furnace_type=:type AND effective_month=:value.effectiveMonth AND revision=:revision", params);
      if (count != 1) throw new OptimisticLockingFailureException("该年度定额已变更，请刷新后重试");
    }
    try {
      db.getJdbcTemplate().update("""
          INSERT INTO lp_business_change_log
          (biz_domain,biz_type,biz_id,field_name,field_label,before_value,after_value,change_source,
           change_reason,changed_by,changed_by_name,changed_at,submit_batch_no)
          VALUES ('FURNACE_SHIFT_QUOTA',?,?,'quota','炉焊单班能耗定额',?,?,?,?,?,?,?,?)
          """, next.furnaceType().name(), Integer.valueOf(next.year()), previous == null ? null : json.writeValueAsString(previous.quota()),
          json.writeValueAsString(next), batch == null ? "MANUAL" : "EXCEL", reason, actor.id(), actor.name(), time, batch);
    } catch (JsonProcessingException ex) {
      throw new IllegalStateException("无法保存炉焊定额变更记录", ex);
    }
  }

  public List<Change> history(FurnaceType type, int year) {
    return db.query("""
        SELECT change_source,change_reason,changed_by_name,changed_at,before_value,after_value
        FROM lp_business_change_log WHERE biz_domain='FURNACE_SHIFT_QUOTA' AND biz_type=:type
          AND biz_id=:year ORDER BY id DESC
        """, Map.of("year", year, "type", type.name()), (r, i) -> new Change(r.getString(1), r.getString(2), r.getString(3),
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
