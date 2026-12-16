package com.sanhua.marketingcost.service.pricing.monthly;

import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionRetryPolicy.Failure;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Resolves only a BOM row without a material code, using the price source's specification. */
@Component
public final class BomSpecificationPriceIdentity {
  private final JdbcTemplate jdbc;
  public BomSpecificationPriceIdentity(JdbcTemplate jdbc) { this.jdbc = jdbc; }

  public record Identity(String materialCode,String unit) {}

  public Identity resolve(MonthlyMaterialPrices.Context context, String organization, String specification) {
    if (specification == null || specification.isBlank())
      throw new MonthlyPriceProblem(Failure.MISSING, "BOM未填写料号或规格，无法匹配价格");
    String spec = specification.trim();
    for (var query : priceSources(context, organization, spec)) {
      var codes = new TreeSet<String>();
      var units = new TreeSet<String>();
      for (var row : jdbc.queryForList(query.sql(), query.arguments().toArray())) {
        // SQL collation must not turn different specification text into an exact match.
        if (!spec.equals(Objects.toString(row.get("specification"), "").trim())) continue;
        String code = Objects.toString(row.get("material_code"), "").trim();
        codes.add(code);
        String unit=Objects.toString(row.get("unit"),"").trim();
        if(!unit.isEmpty())units.add(unit);
      }
      if (codes.size() > 1)
        throw new MonthlyPriceProblem(Failure.INVALID_INPUT,
            "BOM规格“" + spec + "”对应多个价格料号：" + String.join("、", codes));
      if (!codes.isEmpty()) return new Identity(codes.first(),units.isEmpty()?null:units.first());
    }
    throw new MonthlyPriceProblem(Failure.MISSING, "BOM规格“" + spec + "”未找到对应价格来源");
  }

  /** All same-drawing price identities compete only after the original coded row is missing. */
  Set<String> drawingPriceCodes(MonthlyMaterialPrices.Context context, String org, String drawing, String unit) {
    var codes = new LinkedHashSet<String>();
    var sources = new ArrayList<>(priceSources(context, org, drawing));
    sources.add(new Query("SELECT material_code,spec AS specification,unit FROM lp_price_fixed_item_srm_raw"
        + " WHERE dt=(SELECT MAX(dt) FROM lp_price_fixed_item_srm_raw) AND company=? AND spec=?",
        List.of(company(org), drawing)));
    for (var query : sources) {
      for (var row : jdbc.queryForList(query.sql(), query.arguments().toArray())) {
        if (!drawing.equals(Objects.toString(row.get("specification"), "").trim())) continue;
        String sourceUnit = Objects.toString(row.get("unit"), "").trim();
        if (!sourceUnit.isEmpty() && MonthlyInquiryPriceSource.compatibleUnit(unit, sourceUnit)) {
          codes.add(Objects.toString(row.get("material_code"), "").trim());
        }
      }
    }
    return codes;
  }

  Map<String, Set<String>> drawingNumbers(MonthlyMaterialPrices.Context context, String org, Collection<String> codes) {
    var result = new HashMap<String, Set<String>>();
    if (codes.isEmpty()) return result;
    // The price service also runs on U9-only schemas without the electronic drawing module.
    Integer installed = jdbc.queryForObject("""
        SELECT count(*) FROM information_schema.tables WHERE table_schema=database()
        AND table_name IN ('lp_electronic_drawing_source_node','lp_quote_bom_preparation_record')
        """, Integer.class);
    if (!Objects.equals(installed, 2)) return result;
    var args = new ArrayList<Object>(List.of(context.oaFormItemId(), context.oaNo(), context.month().toString(), org));
    args.addAll(codes);
    String placeholders = String.join(",", Collections.nCopies(codes.size(), "?"));
    jdbc.query("""
        SELECT DISTINCT n.resolved_material_code, n.drawing_code FROM lp_quote_bom_preparation_record p
        JOIN lp_electronic_drawing_source_node n ON n.supplement_version_id=p.electronic_source_version_id
        WHERE p.active_flag=1 AND p.oa_form_item_id=? AND p.oa_no=? AND p.cost_period_month=? AND p.price_org_code=?
          AND n.drawing_code IS NOT NULL AND n.resolved_material_code IN (
        """ + placeholders + ")", rs -> {
          String drawing = rs.getString("drawing_code").trim();
          if (!drawing.isEmpty() && !drawing.equals("/") && !drawing.equals("-"))
            result.computeIfAbsent(rs.getString("resolved_material_code"), key -> new TreeSet<>()).add(drawing);
        }, args.toArray());
    return result;
  }

  record PurchaseTerms(String drawing, String model, String specification, boolean designated) {}

  /** Only the active master in the BOM organization can provide additional drawing identifiers. */
  Map<String, PurchaseTerms> purchaseTerms(MonthlyMaterialPrices.Context context, String org, Collection<String> codes) {
    var result = new HashMap<String, PurchaseTerms>();
    var all = List.copyOf(codes);
    for (int start = 0; start < all.size(); start += 256) {
      var chunk = all.subList(start, Math.min(start + 256, all.size()));
      String placeholders = String.join(",", Collections.nCopies(chunk.size(), "?"));
      var args = new ArrayList<Object>();
      args.add(com.sanhua.marketingcost.enums.MaterialOrganization.fromPriceOrgCode(org).getCode());
      args.addAll(chunk);
      jdbc.query("SELECT material_code,drawing_no,material_model,material_spec FROM lp_material_master_raw"
          + " WHERE organization_code=? AND active_flag=1 AND material_code IN (" + placeholders + ")", row -> {
        var terms = new PurchaseTerms(row.getString("drawing_no"), row.getString("material_model"),
            row.getString("material_spec"), false);
        result.merge(row.getString("material_code"), terms,
            (a, b) -> a.equals(b) ? a : new PurchaseTerms(null, null, null, true));
      }, args.toArray());
      // A missing explicitly designated source cannot be replaced by an unrestricted drawing price.
      args.clear();
      args.addAll(List.of(context.businessUnitType(), org, context.month().toString()));
      args.addAll(chunk);
      jdbc.query("SELECT DISTINCT material_code FROM lp_material_price_type WHERE business_unit_type=?"
          + " AND price_org_code=? AND period=? AND manual_priority IS NOT NULL AND material_code IN ("
          + placeholders + ")", row -> {
        result.put(row.getString("material_code"), new PurchaseTerms(null, null, null, true));
      }, args.toArray());
    }
    return result;
  }

  boolean hasHouseholdDrawing(MonthlyMaterialPrices.Context context, String drawing) {
    return Boolean.TRUE.equals(jdbc.queryForObject("""
        SELECT EXISTS(SELECT 1 FROM lp_household_inquiry_price p
        JOIN lp_household_inquiry_import_batch b ON b.id=p.import_batch_id
        WHERE p.business_unit_type=? AND p.specification=? AND b.status='PUBLISHED' AND b.source_month<=?)
        """, Boolean.class, context.businessUnitType(), drawing, context.month().toString()));
  }

  private List<Query> priceSources(MonthlyMaterialPrices.Context context, String organization, String spec) {
    String business = context.businessUnitType(), month = context.month().toString();
    String sourceMonth=jdbc.queryForObject("SELECT MAX(pricing_month) FROM (SELECT pricing_month FROM lp_price_linked_item WHERE business_unit_type=? AND org_code=? AND source_kind='PUBLIC' AND deleted=0 AND rule_status IN ('LEGACY','PUBLISHED') AND pricing_month<=? UNION ALL SELECT pricing_month FROM lp_price_range_factor_rule WHERE business_unit_type=? AND org_code=? AND rule_status IN ('LEGACY','PUBLISHED','VOIDED') AND pricing_month<=?) available_months",String.class,business,organization,month,business,organization,month);
    if(sourceMonth==null)sourceMonth=month;
    // These queries identify an existing material; ordinary adapters still select its current
    // price and supplier. Neither the original BOM nor any source row is updated.
    return List.of(
        new Query("SELECT material_code,specification,pricing_unit AS unit FROM lp_material_monthly_price WHERE business_unit_type=? AND pricing_month=? AND (organization_mask & ?)!=0 AND specification=? AND "+com.sanhua.marketingcost.mapper.monthly.MonthlyPriceStorageMapper.CURRENT.replace("&amp;","&").replace("&lt;","<"),
            List.of(business, month, "210".equals(organization) ? 1 : 2, spec)),
        new Query("SELECT p.material_code,p.specification,b.pricing_unit AS unit FROM lp_household_inquiry_price p JOIN lp_household_inquiry_import_batch b ON b.id=p.import_batch_id WHERE p.business_unit_type=? AND b.status='PUBLISHED' AND b.source_month<=? AND p.specification=?",
            List.of(business,month,spec)),
        new Query("SELECT material_code,spec_model AS specification,unit FROM lp_price_linked_item WHERE business_unit_type=? AND org_code=? AND deleted=0 AND rule_status IN ('LEGACY','PUBLISHED') AND ((source_kind='PUBLIC' AND pricing_month=?) OR (source_kind='TECH_SUPPLEMENTAL' AND technical_publication_status='AVAILABLE' AND pricing_month<=?)) AND spec_model=?",
            List.of(business, organization, sourceMonth, month, spec)),
        new Query("SELECT material_code,spec_model AS specification,material_unit AS unit FROM lp_settlement_price WHERE business_unit_type=? AND active=1 AND voided_at IS NULL AND price_month<=? AND spec_model=?",
            List.of(business, month, spec)),
        new Query("SELECT material_code,spec_model AS specification,price_unit AS unit FROM lp_price_range_factor_rule p WHERE business_unit_type=? AND org_code=? AND (pricing_month IS NULL OR pricing_month=?) AND rule_status IN ('LEGACY','PUBLISHED') AND spec_model=? AND "+com.sanhua.marketingcost.mapper.PriceRangeFactorRuleMapper.NOT_MASKED_BY_WITHDRAWAL,
            List.of(business, organization, sourceMonth, spec)),
        new Query("SELECT material_code,spec_model AS specification,unit FROM lp_price_range_item WHERE business_unit_type=? AND org_code=? AND spec_model=? AND (range_basis IS NULL OR range_basis='QTY')",
            List.of(business, organization, spec)),
        new Query("SELECT material_code,spec_model AS specification,unit FROM lp_price_fixed_item WHERE business_unit_type=? AND org_code=? AND fixed_price IS NOT NULL AND spec_model=?",
            List.of(business, organization, spec)),
        new Query("SELECT material_code,spec AS specification,unit FROM ods_sy_v_mm_material_jt_price_cg05_df WHERE company_name=? AND dt=(SELECT MAX(dt) FROM ods_sy_v_mm_material_jt_price_cg05_df) AND spec=?",
            List.of(company(organization), spec)),
        new Query("SELECT material_code,specification,pricing_unit AS unit FROM lp_invoice_price p WHERE business_unit_type=? AND org_code=? AND specification=? AND p.row_voided=0 AND EXISTS (SELECT 1 FROM lp_invoice_import_batch b WHERE b.id=p.batch_id AND b.voided_at IS NULL) AND p.batch_id=(SELECT MAX(n.batch_id) FROM lp_invoice_price n WHERE n.business_unit_type=p.business_unit_type AND n.org_code=p.org_code AND n.material_code=p.material_code)",
            List.of(business, organization, spec)),
        new Query("SELECT material_code,spec AS specification,unit FROM ods_sy_v_mm_material_order_price_cg05_df WHERE company_name=? AND dt=(SELECT MAX(dt) FROM ods_sy_v_mm_material_order_price_cg05_df) AND spec=?",
            List.of(company(organization), spec)),
        new Query("SELECT JSON_UNQUOTE(JSON_EXTRACT(JSON_UNQUOTE(JSON_EXTRACT(rule_json,'$.document')),'$.materialCode')) AS material_code,JSON_UNQUOTE(JSON_EXTRACT(JSON_UNQUOTE(JSON_EXTRACT(rule_json,'$.document')),'$.specification')) AS specification,JSON_UNQUOTE(JSON_EXTRACT(JSON_UNQUOTE(JSON_EXTRACT(rule_json,'$.document')),'$.unit')) AS unit FROM lp_inquiry_rule r WHERE business_unit_type=? AND price_month<=? AND specification_key=? AND r.row_voided=0 AND EXISTS (SELECT 1 FROM lp_inquiry_import_batch b WHERE b.id=r.batch_id AND b.status<>'VOIDED')             AND NOT EXISTS (SELECT 1 FROM lp_inquiry_rule newer WHERE newer.business_unit_type=r.business_unit_type               AND newer.identity_key=r.identity_key AND newer.batch_id>r.batch_id AND newer.price_month<=?)",
            List.of(business,month,com.sanhua.marketingcost.service.pricing.inquiry.InquiryNames.normalize(spec),month)));
  }

  private static String company(String organization) {
    return switch (organization) {
      case "210" -> "浙江三花商用制冷有限公司";
      case "220" -> "浙江三花板换科技有限公司";
      default -> throw new IllegalArgumentException("未知取价组织");
    };
  }
  private record Query(String sql, List<?> arguments) {}
}
