package com.sanhua.marketingcost.service.plateweight;

import static com.sanhua.marketingcost.service.plateweight.PlateMakeWeight.plain;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.namedparam.BeanPropertySqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class PlateWeightStore {
  public record Entry(long id, long revision, PlateMakeWeight weight, String updatedByName, LocalDateTime updatedAt) {}
  public record Page(List<Entry> records, long total) {}
  public record Operator(long id, String name) {}
  private record Write(String key, PlateMakeWeight value, Operator actor, LocalDateTime time, Entry previous) {}

  private static final String FIELDS = """
      identity_key=:key, sequence_no=:value.input.sequenceNo, category=:value.input.category,
      process_type=:value.input.processType, part_no=:value.input.partNo,
      part_name=:value.input.partName, part_model=:value.input.partModel,
      material_no=:value.input.materialNo, material_spec=:value.input.materialSpec,
      length_mm=:value.input.length, allowance=:value.input.allowance, width_mm=:value.input.width,
      thickness_mm=:value.input.thickness, radius_mm=:value.input.radius, pieces=:value.input.pieces,
      density=:value.input.density, net_volume_cm3=:value.input.netVolume, remark=:value.input.remark,
      gross_volume_cm3=:value.grossVolume, gross_weight_kg=:value.grossWeight, net_weight_kg=:value.netWeight,
      scrap_volume_cm3=:value.scrapVolume, scrap_weight_kg=:value.scrapWeight,
      updated_by=:actor.id, updated_by_name=:actor.name, updated_at=:time
      """;
  private final NamedParameterJdbcTemplate db;

  public PlateWeightStore(NamedParameterJdbcTemplate db) {
    this.db = db;
  }

  public Page list(String keyword, int page, int size) {
    if (page < 1 || size < 1 || size > 200) throw new IllegalArgumentException("页码从 1 开始，每页最多 200 条");
    String filter = keyword.isBlank() ? "" : """
         WHERE LOCATE(:keyword, part_model)>0 OR LOCATE(:keyword, part_no)>0 OR LOCATE(:keyword, material_no)>0
            OR LOCATE(:keyword, part_name)>0 OR LOCATE(:keyword, category)>0
            OR LOCATE(:keyword, process_type)>0 OR LOCATE(:keyword, material_spec)>0
        """;
    var params = Map.of("keyword", keyword.strip(), "limit", size, "offset", (long) (page - 1) * size);
    long total = db.queryForObject("SELECT COUNT(*) FROM lp_plate_make_weight " + filter, params, Long.class);
    var records = db.query("SELECT * FROM lp_plate_make_weight " + filter
        + " ORDER BY updated_at DESC, id ASC LIMIT :limit OFFSET :offset", params, PlateWeightStore::entry);
    return new Page(records, total);
  }

  Entry lock(long id, long revision) {
    var rows = db.query("SELECT * FROM lp_plate_make_weight WHERE id=:id FOR UPDATE",
        Map.of("id", id), PlateWeightStore::entry);
    if (rows.isEmpty() || rows.getFirst().revision() != revision) throw stale();
    return rows.getFirst();
  }

  Map<String, Entry> find(Set<String> keys, boolean lock) {
    var result = new HashMap<String, Entry>();
    var ordered = keys.stream().sorted().toList();
    for (int i = 0; i < ordered.size(); i += 500) {
      var batch = ordered.subList(i, Math.min(i + 500, ordered.size()));
      var rows = db.query("SELECT * FROM lp_plate_make_weight WHERE identity_key IN (:keys)"
              + " ORDER BY identity_key" + (lock ? " FOR UPDATE" : ""),
          Map.of("keys", batch), PlateWeightStore::entry);
      for (var row : rows) result.put(row.weight().key(), row);
    }
    return result;
  }

  long save(Entry previous, PlateMakeWeight value, Operator actor, LocalDateTime time) {
    var params = new BeanPropertySqlParameterSource(new Write(value.key(), value, actor, time, previous));
    try {
      if (previous == null) {
        var ids = new GeneratedKeyHolder();
        db.update("INSERT INTO lp_plate_make_weight SET " + FIELDS + ", created_by=:actor.id, created_at=:time",
            params, ids, new String[]{"id"});
        return ids.getKey().longValue();
      }
      int count = db.update("UPDATE lp_plate_make_weight SET " + FIELDS
          + ", revision=revision+1 WHERE id=:previous.id AND revision=:previous.revision", params);
      if (count != 1) throw stale();
      return previous.id();
    } catch (DuplicateKeyException conflict) {
      throw new OptimisticLockingFailureException("原材料料号或无料号的型号已存在，请刷新后核对", conflict);
    }
  }

  private static OptimisticLockingFailureException stale() {
    return new OptimisticLockingFailureException("这条重量数据已被修改，请刷新后再编辑");
  }

  private static Entry entry(ResultSet r, int index) throws SQLException {
    var input = new PlateMakeWeight.Input(r.getString("sequence_no"), r.getString("category"),
        r.getString("process_type"), r.getString("part_no"), r.getString("part_name"), r.getString("part_model"),
        r.getString("material_no"), r.getString("material_spec"),
        plain(r.getBigDecimal("length_mm")), plain(r.getBigDecimal("allowance")), plain(r.getBigDecimal("width_mm")),
        plain(r.getBigDecimal("thickness_mm")), plain(r.getBigDecimal("radius_mm")), r.getString("pieces"),
        plain(r.getBigDecimal("density")), plain(r.getBigDecimal("net_volume_cm3")), r.getString("remark"));
    var weight = new PlateMakeWeight(input, plain(r.getBigDecimal("gross_volume_cm3")),
        plain(r.getBigDecimal("gross_weight_kg")), plain(r.getBigDecimal("net_weight_kg")),
        plain(r.getBigDecimal("scrap_volume_cm3")), plain(r.getBigDecimal("scrap_weight_kg")));
    return new Entry(r.getLong("id"), r.getLong("revision"), weight,
        r.getString("updated_by_name"), r.getObject("updated_at", LocalDateTime.class));
  }
}
