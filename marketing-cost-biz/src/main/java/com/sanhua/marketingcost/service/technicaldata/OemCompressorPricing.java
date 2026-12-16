package com.sanhua.marketingcost.service.technicaldata;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.entity.BomRawHierarchy;
import com.sanhua.marketingcost.entity.QuoteBomMonthlySnapshot;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.mapper.QuoteBomMonthlySnapshotMapper;
import com.sanhua.marketingcost.service.costing.QuoteItemOem;
import com.sanhua.marketingcost.service.costing.QuoteItemOemStore;
import com.sanhua.marketingcost.service.costing.OemCompressorMaterial;
import com.sanhua.marketingcost.service.quotebom.MonthlyBomSnapshotDetailService;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 已选 OEM 的压缩机一律按一件整机采购，不依赖原始、图库或补录 BOM。 */
@Service
public class OemCompressorPricing {
  private final QuoteItemOemStore selections;
  private static final String DIRECT = "OEM_DIRECT_V1";
  private final JdbcTemplate jdbc;
  private final OaMessageCodec codec;
  private final QuoteBomMonthlySnapshotMapper snapshots;
  private final MonthlyBomSnapshotDetailService details;

  public OemCompressorPricing(QuoteItemOemStore selections, JdbcTemplate jdbc, OaMessageCodec codec,
      QuoteBomMonthlySnapshotMapper snapshots, MonthlyBomSnapshotDetailService details) {
    this.selections = selections;
    this.jdbc = jdbc;
    this.codec = codec;
    this.snapshots = snapshots;
    this.details = details;
  }

  public static final class MissingPrice extends RuntimeException {
    public MissingPrice(String model, RuntimeException cause) {
      super("本月未查到 OEM 压缩机“" + model + "”的整机价格，请在技术补录的价格模块填写固定不含税单价", cause);
    }
  }

  record Purchase(OemCompressorMaterial material, String evidence, String fingerprint) {}

  boolean enabled(Long itemId) {
    return selections.forItem(itemId).enabled();
  }

  public boolean candidate(QuoteBomReadContext context) {
    return resolve(context) != null;
  }

  Purchase resolve(QuoteBomReadContext context) {
    return resolve(context, selections.forItem(context.oaFormItemId()));
  }

  Purchase resolve(QuoteBomReadContext context, QuoteItemOem oem) {
    if (!oem.enabled()) return null;
    var material = OemCompressorMaterial.resolve(jdbc, context.materialOrganizationCode(), context.productCode(),
        context.productName(), context.productModel(), context.productSpec());
    if (material == null) return null;
    var key = codec.dataFingerprint(List.of(QuoteItemOem.COMPRESSOR, context.oaFormItemId(), context.oaNo(),
        context.businessUnitType(), context.priceOrgCode(), context.materialOrganizationCode(),
        context.productCode(), context.accountingMonth(), material, DIRECT));
    return new Purchase(material, DIRECT, key);
  }

  /** 按报价行、月份和采购身份隔离。只读页面不新建，历史快照不参与任何通用 BOM 复用。 */
  public QuoteBomMonthlySnapshot snapshot(QuoteBomReadContext context, String customer, String packaging, boolean create) {
    var purchase = resolve(context);
    if (purchase == null) return null;
    var existing = snapshots.selectOne(Wrappers.<QuoteBomMonthlySnapshot>lambdaQuery()
        .eq(QuoteBomMonthlySnapshot::getSourceOaFormItemId, context.oaFormItemId())
        .eq(QuoteBomMonthlySnapshot::getBomSource, QuoteItemOem.COMPRESSOR)
        .eq(QuoteBomMonthlySnapshot::getCostPeriodMonth, context.accountingMonth())
        .eq(QuoteBomMonthlySnapshot::getStructureFingerprint, purchase.fingerprint()));
    if (existing != null) {
      if (details.load(existing.getId()).size() != 1) throw new IllegalStateException("OEM 压缩机整机取价明细不完整");
      return existing;
    }
    if (!create) return null;
    String batch = "OEM:" + purchase.fingerprint().substring(0, 48);
    var snapshot = new QuoteBomMonthlySnapshot();
    snapshot.setProductCode(context.productCode());
    snapshot.setPriceOrgCode(context.priceOrgCode());
    snapshot.setBusinessUnitType(context.businessUnitType());
    snapshot.setMaterialOrganizationCode(context.materialOrganizationCode());
    snapshot.setCustomerCode(Objects.toString(customer, ""));
    snapshot.setPackageMethod(Objects.toString(packaging, ""));
    snapshot.setCostPeriodMonth(context.accountingMonth());
    snapshot.setBomSource(QuoteItemOem.COMPRESSOR);
    snapshot.setBomPurpose("主制造");
    snapshot.setBomVersion(purchase.evidence());
    snapshot.setSyncType(QuoteItemOem.COMPRESSOR);
    snapshot.setSyncStatus("SUCCESS");
    snapshot.setSyncAt(context.scanAt());
    snapshot.setSyncBy("系统");
    snapshot.setSourceOaNo(context.oaNo());
    snapshot.setSourceOaFormItemId(context.oaFormItemId());
    snapshot.setBomBatchId(batch);
    snapshot.setStructureFingerprint(purchase.fingerprint());
    snapshot.setLineCount(1);
    snapshot.setActiveFlag(0);
    snapshots.insert(snapshot);
    details.save(snapshot.getId(), List.of(purchaseRow(context, purchase.material(), batch)));
    return snapshot;
  }

  private static BomRawHierarchy purchaseRow(QuoteBomReadContext context, OemCompressorMaterial material, String batch) {
    var row = new BomRawHierarchy();
    row.setTopProductCode(context.productCode());
    row.setMaterialCode(material.code());
    row.setMaterialName(material.name());
    row.setMaterialSpec(material.model());
    row.setFrozenPricingUnit(material.unit());
    row.setPath("/" + context.productCode() + "/");
    row.setLevel(0);
    row.setSortSeq(0);
    row.setQtyPerParent(BigDecimal.ONE);
    row.setQtyPerTop(BigDecimal.ONE);
    row.setIsLeaf(1);
    row.setShapeAttr("采购件");
    row.setSourceCategory("采购件");
    row.setSourceType(QuoteItemOem.COMPRESSOR);
    row.setSourceLineKey(batch);
    row.setBuildBatchId(batch);
    row.setPriceOrgCode(context.priceOrgCode());
    row.setBusinessUnitType(context.businessUnitType());
    row.setBomPurpose("主制造");
    row.setBuiltAt(context.scanAt());
    row.setEffectiveFrom(YearMonth.parse(context.accountingMonth()).atDay(1));
    return row;
  }
}
