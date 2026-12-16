package com.sanhua.marketingcost.service.costing;

import java.math.BigDecimal;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/** 复用停用的 OEM 配置表。只读写业务单元下的保留键，旧料号记录不参与匹配。 */
@Repository
public class OemCompressorRates {
  public static final String SOURCE_TABLE = "lp_oem_product_config";
  private static final String KEY = "@RATE:OEM_COMPRESSOR";
  private static final String NAME = "压缩机 OEM 费用率";
  private static final BigDecimal DEFAULT_RATE = new BigDecimal("0.040000");
  private final JdbcTemplate jdbc;

  public OemCompressorRates(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public record Rate(Long id, BigDecimal rate, long revision) {}

  public Rate current(String unit) {
    if (!StringUtils.hasText(unit)) throw new IllegalArgumentException("缺少压缩机 OEM 费用率所属业务单元");
    return jdbc.query("""
        SELECT id, oem_rate, revision, product_name, product_model, product_spec
        FROM lp_oem_product_config WHERE business_unit_type=? AND product_code=?
        """, rows -> {
          if (!rows.next()) return new Rate(null, DEFAULT_RATE, 0);
          if (!NAME.equals(rows.getString("product_name")) || rows.getString("product_model") != null
              || rows.getString("product_spec") != null) {
            throw new IllegalStateException("压缩机 OEM 费用率配置键与已有料号冲突，请核对配置");
          }
          var value = rows.getBigDecimal("oem_rate");
          if (value == null || value.signum() < 0 || value.compareTo(BigDecimal.ONE) > 0) {
            throw new IllegalStateException("压缩机 OEM 费用率无效，请核对配置");
          }
          return new Rate(rows.getLong("id"), value, rows.getLong("revision"));
        }, unit, KEY);
  }

  @Transactional
  public Rate save(String unit, BigDecimal rate, long expectedRevision) {
    if (rate == null || rate.signum() < 0 || rate.compareTo(BigDecimal.ONE) > 0
        || rate.stripTrailingZeros().scale() > 6) {
      throw new IllegalArgumentException("压缩机 OEM 费用率请输入 0% 至 100%，百分数最多保留四位小数");
    }
    var previous = current(unit);
    if (expectedRevision != previous.revision()) throw conflict();
    if (previous.id() == null) {
      try {
        jdbc.update("""
            INSERT INTO lp_oem_product_config(business_unit_type, product_code, product_name, oem_rate)
            VALUES (?, ?, ?, ?)
            """, unit, KEY, NAME, rate);
      } catch (DuplicateKeyException concurrentInsert) {
        throw conflict();
      }
    } else {
      int updated = jdbc.update("""
          UPDATE lp_oem_product_config SET oem_rate=?, revision=revision+1
          WHERE business_unit_type=? AND product_code=? AND id=? AND revision=?
          """, rate, unit, KEY, previous.id(), expectedRevision);
      if (updated != 1) throw conflict();
    }
    return current(unit);
  }

  private static OptimisticLockingFailureException conflict() {
    return new OptimisticLockingFailureException("压缩机 OEM 费用率已被其他人修改，请核对最新费率后再编辑");
  }
}
