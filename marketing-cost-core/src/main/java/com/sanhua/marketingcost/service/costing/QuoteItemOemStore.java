package com.sanhua.marketingcost.service.costing;

import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.util.QuoteProductIdentityUtils;
import java.util.HashMap;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.util.StringUtils;

@Repository
public class QuoteItemOemStore {
  private final JdbcTemplate jdbc;
  private final OemCompressorRates compressorRates;

  public QuoteItemOemStore(JdbcTemplate jdbc, OemCompressorRates compressorRates) {
    this.jdbc = jdbc;
    this.compressorRates = compressorRates;
  }

  /** 仅供已选 OEM 的报价行使用。产品识别用料品组织，费率归属用报价业务单元。 */
  public OemCompressorRates.Rate compressorRate(OaForm form, OaFormItem item, String productCode) {
    String unit = StringUtils.hasText(item.getBusinessUnitType()) ? item.getBusinessUnitType() : form.getBusinessUnitType();
    return compressor(form, item, productCode, unit) ? compressorRates.current(unit) : null;
  }

  public boolean directPurchase(OaForm form, OaFormItem item, QuoteItemOem selection) {
    if (!selection.enabled()) return false;
    String unit = StringUtils.hasText(item.getBusinessUnitType()) ? item.getBusinessUnitType() : form.getBusinessUnitType();
    return compressor(form, item, QuoteProductIdentityUtils.resolveCostingCode(item), unit);
  }

  private boolean compressor(OaForm form, OaFormItem item, String productCode, String unit) {
    var org = MaterialOrganization.quoteDataForQuoteProduct(form.getProcessCode(), form.getOaNo(), unit,
        item.getProductName(), item.getSunlModel(), item.getMaterialNo());
    return OemCompressorMaterial.matches(jdbc, org.materialOrganizationCode(), productCode,
        item.getProductName(), item.getSunlModel(), item.getSpec());
  }

  public QuoteItemOem forItem(Long itemId) {
    if (itemId == null) return QuoteItemOem.ORDINARY;
    return jdbc.query("SELECT auxiliary_required, tooling_overhaul_included FROM lp_quote_item_oem WHERE oa_form_item_id=?",
        rows -> rows.next() ? new QuoteItemOem(true, rows.getBoolean(1), rows.getBoolean(2)) : QuoteItemOem.ORDINARY, itemId);
  }

  /** 费用跟随本次已生成的一件整机，不能只凭名称、报价产品类型或历史无 BOM 状态免计。 */
  public boolean usesCompressorPurchase(Long itemId, String month, String productCode) {
    if (itemId == null || month == null || productCode == null) return false;
    return Boolean.TRUE.equals(jdbc.queryForObject("""
        SELECT EXISTS(
          SELECT 1 FROM lp_quote_costing_workspace w
          JOIN lp_quote_effective_bom_node n ON n.build_batch_id=CAST(w.current_bom_build_batch_id AS BINARY)
          JOIN lp_quote_bom_monthly_snapshot s ON s.id=n.origin_monthly_snapshot_id
          WHERE w.oa_form_item_id=? AND w.period_month=? AND w.product_code=?
          AND n.top_product_code=CAST(w.product_code AS BINARY) AND n.cost_period_month=CAST(w.period_month AS BINARY)
          AND n.node_level=0 AND n.effective_material_shape='PURCHASE' AND n.source_bom_type=?
          AND s.source_oa_form_item_id=w.oa_form_item_id AND s.bom_source=CAST(n.source_bom_type AS BINARY)
          AND s.bom_batch_id=CAST(n.source_bom_batch_id AS BINARY) AND s.line_count=1)
        """, Boolean.class, itemId, month, productCode, QuoteItemOem.COMPRESSOR));
  }

  public Map<Long, QuoteItemOem> forForm(long formId) {
    return jdbc.query("SELECT oa_form_item_id, auxiliary_required, tooling_overhaul_included FROM lp_quote_item_oem WHERE oa_form_id=?",
        rows -> {
          var result = new HashMap<Long, QuoteItemOem>();
          while (rows.next()) result.put(rows.getLong(1), new QuoteItemOem(true, rows.getBoolean(2), rows.getBoolean(3)));
          return result;
        }, formId);
  }

  public void save(long formId, long itemId, QuoteItemOem choice) {
    if (choice.enabled()) {
      jdbc.update("""
          INSERT INTO lp_quote_item_oem (oa_form_item_id, oa_form_id, auxiliary_required, tooling_overhaul_included)
          VALUES (?, ?, ?, ?) AS incoming ON DUPLICATE KEY UPDATE
              auxiliary_required=incoming.auxiliary_required, tooling_overhaul_included=incoming.tooling_overhaul_included
          """, itemId, formId, choice.auxiliaryRequired(), choice.toolingOverhaulIncluded());
    } else {
      jdbc.update("DELETE FROM lp_quote_item_oem WHERE oa_form_id=? AND oa_form_item_id=?", formId, itemId);
    }
  }
}
