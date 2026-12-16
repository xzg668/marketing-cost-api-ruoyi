package com.sanhua.marketingcost.service;

import com.sanhua.marketingcost.entity.BusinessChangeLog;
import com.sanhua.marketingcost.mapper.BusinessChangeLogMapper;
import com.sanhua.marketingcost.mapper.FactorIdentityMapper;
import com.sanhua.marketingcost.mapper.PriceLinkedItemMapper;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Set;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 只修正本行投料用的克重。导入公式、原件和已采用的价格均保持原值。 */
@Service
@lombok.RequiredArgsConstructor
public class LinkedNetWeights {
  private final FactorIdentityMapper identities;
  private final PriceLinkedItemMapper items;
  private final BusinessChangeLogMapper changes;

  public record Change(String businessUnitType, BigDecimal expectedNetWeight, BigDecimal netWeight) {}

  public record Value(long id, String month, String org, String materialCode, String supplierCode,
      BigDecimal netWeight) {}
  public record Audit(Value before, Value after) {}

  @Transactional
  public Audit correct(long id, Change change, String operator) {
    String unit = change.businessUnitType();
    if (unit == null || !Set.of("COMMERCIAL", "HOUSEHOLD").contains(unit)
        || !unit.equals(BusinessUnitContext.getCurrentBusinessUnitType()) && !BusinessUnitContext.isAdmin())
      throw new AccessDeniedException("无权修改该业务单元的联动净重");
    BigDecimal grams = change.netWeight();
    if (grams == null || grams.signum() <= 0 || grams.stripTrailingZeros().scale() > 6
        || (long) grams.precision() - grams.scale() > 12)
      throw new IllegalArgumentException("净重须大于 0，整数最多 12 位、小数最多 6 位，单位为克");

    // 与发布、失效共用锁，避免旧页面把更正写到已被替换的版本。
    identities.lockForFinancePublication(unit);
    var row = items.lockCurrentOriginal(unit, id);
    if (row == null) throw new IllegalArgumentException("该联动原稿已失效或已被替换，请刷新后重试");
    BigDecimal before = row.getNetWeight();
    var previous = new Value(id, row.getPricingMonth(), row.getOrgCode(), row.getMaterialCode(), row.getSupplierCode(), before);
    if (before != null && before.compareTo(grams) == 0) return new Audit(previous, previous);
    if (before == null ? change.expectedNetWeight() != null
        : change.expectedNetWeight() == null || before.compareTo(change.expectedNetWeight()) != 0)
      throw new IllegalArgumentException("该行净重已变更，请核对最新值后再修改");
    if (items.correctNetWeight(unit, id, grams) != 1)
      throw new IllegalStateException("联动净重保存失败");

    var log = new BusinessChangeLog();
    log.setBizDomain("PRICE_LINKED");
    log.setBizType("NET_WEIGHT");
    log.setBizId(id);
    log.setBizDetailId(row.getSourceUploadBatchId());
    log.setFieldName("net_weight");
    log.setFieldLabel("产品净重（克）");
    log.setBeforeValue(before == null ? null : before.stripTrailingZeros().toPlainString());
    log.setAfterValue(grams.stripTrailingZeros().toPlainString());
    log.setChangeReason(row.getPricingMonth() + " / " + row.getOrgCode() + " / " + row.getMaterialCode()
        + " / " + row.getSupplierCode() + " 投料毛重更正");
    log.setChangedByName(operator);
    log.setChangedAt(LocalDateTime.now(com.sanhua.marketingcost.util.CostPricingPeriodUtils.BUSINESS_ZONE));
    log.setChangeSource("FINANCE_REVIEW");
    if (changes.insert(log) != 1) throw new IllegalStateException("联动净重修改记录保存失败");
    return new Audit(previous, new Value(id, row.getPricingMonth(), row.getOrgCode(), row.getMaterialCode(),
        row.getSupplierCode(), grams));
  }
}
