package com.sanhua.marketingcost.service.materialshape;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.entity.MaterialScrapRef;
import com.sanhua.marketingcost.entity.U9BomByproductMaster;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.U9BomByproductMasterMapper;
import com.sanhua.marketingcost.mapper.U9ByproductQuery;
import com.sanhua.marketingcost.service.MakePartScrapMappingService;
import com.sanhua.marketingcost.service.settlement.BomSettlementNode;
import com.sanhua.marketingcost.service.technicaldata.TechnicalNetWeights;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/** 委外计价与成本复用共用当月映射、本层副产品和有效净重。历史成本展示只读原底稿。 */
@Component
public class OutsourceScrapInputs {
  public static final String ZERO_RECOVERY = "OUTSOURCE_ZERO_RECOVERY_V1";

  private final MaterialMasterRawMapper masters;
  private final MakePartScrapMappingService scraps;
  private final TechnicalNetWeights netWeights;
  private final U9BomByproductMasterMapper byproducts;
  private final ObjectMapper json;

  public OutsourceScrapInputs(MaterialMasterRawMapper masters, MakePartScrapMappingService scraps,
      TechnicalNetWeights netWeights, U9BomByproductMasterMapper byproducts, ObjectMapper json) {
    this.masters = masters;
    this.scraps = scraps;
    this.netWeights = netWeights;
    this.byproducts = byproducts;
    this.json = json;
  }

  List<MaterialScrapRef> mappings(String material, String unit, String month) {
    return scraps.listMappings(material, unit, month);
  }

  record Layer(String priceOrganization, String parentMaterialCode, String rawMaterialCode,
      String bomVersion, LocalDate asOfDate) {
    static Layer of(BomSettlementNode parent, BomSettlementNode child, LocalDate date) {
      // 子项所在的用料关系才是当前母件的 BOM 版本。
      return new Layer(parent.priceOrgCode(), parent.materialCode(), child.materialCode(), child.bomVersion(), date);
    }
  }

  boolean noRecovery(Layer layer, List<MaterialScrapRef> refs) {
    // 委外形态下制造结算不一定读取本件副产品，必须直接查 U9。
    if (!refs.isEmpty() || !StringUtils.hasText(layer.rawMaterialCode())) return false;
    var scope = U9ByproductQuery.approvedMainBom(
        layer.priceOrganization(), layer.parentMaterialCode(), layer.bomVersion(), layer.asOfDate());
    return !byproducts.exists(scope.eq(U9BomByproductMaster::getOutputType, "副产品"));
  }

  String pricingUnit(BomSettlementNode child) {
    var raw = masters.selectByLatestBatchAndCodes(List.of(child.materialCode()), null,
        MaterialOrganization.fromPriceOrgCode(child.priceOrgCode()).getCode());
    String unit = raw.size() == 1 ? raw.getFirst().getUnit() : null;
    if (unit == null || unit.isBlank()) {
      throw new QuotationMaterialShapeGap(child.materialCode(), child.materialName(), "缺少SRM取价计量单位");
    }
    return unit;
  }

  record NetWeight(BigDecimal grams, BigDecimal original, Long masterId) {
    void recordIn(Map<String, Object> evidence) {
      evidence.put("netWeightG", grams);
      if (masterId == null) {
        evidence.put("originalNetWeightG", original);
        evidence.put("netWeightSource", "技术更正净重");
      } else {
        evidence.put("netWeightSource", "U9理论净重");
        evidence.put("netWeightSourceId", masterId);
      }
    }
  }

  NetWeight parentNetWeight(String unit, String org, String code, String name) {
    var change = netWeights.find(unit, org, code);
    if (change != null) return new NetWeight(change.afterG(), change.beforeG(), null);
    var source = masters.selectByLatestBatchAndCodes(List.of(code), null,
        MaterialOrganization.fromPriceOrgCode(org).getCode());
    String value = source.size() == 1 ? source.getFirst().getGlobalSeg3TheoreticalNetWeight() : null;
    if (value == null || value.isBlank()) throw new QuotationMaterialShapeGap(code, name, "缺少U9理论净重");
    BigDecimal net;
    try { net = new BigDecimal(value.trim().replace(",", "")); }
    catch (NumberFormatException e) { throw new QuotationMaterialShapeGap(code, name, "U9理论净重不是有效数字"); }
    if (net.signum() < 0) throw new QuotationMaterialShapeGap(code, name, "U9理论净重为负数");
    return new NetWeight(net, null, source.getFirst().getId());
  }

  /** 只核对本产品上次实际采用的回收依据，保持未变化产品的原修订。 */
  public boolean matches(String unit, String month, Map<String, Object> saved) {
    if (ZERO_RECOVERY.equals(saved.get("kind"))) {
      // 按原计价日重查，避免把月中才生效的副产品带入月初的判断。
      var layers = json.convertValue(saved.get("layers"), Layer[].class);
      for (var layer : layers) {
        if (!noRecovery(layer, mappings(layer.rawMaterialCode(), unit, month))) return false;
      }
      return layers.length > 0;
    }
    var refs = mappings((String) saved.get("rawMaterialCode"), unit, month);
    if (refs.size() != 1 || !refs.getFirst().getScrapCode().equals(saved.get("scrapCode"))) return false;
    try {
      var net = parentNetWeight(unit, (String) saved.get("priceOrganization"),
          (String) saved.get("parentMaterialCode"), (String) saved.get("parentMaterialName"));
      return net.grams().compareTo(new BigDecimal(saved.get("netWeightG").toString())) == 0;
    } catch (QuotationMaterialShapeGap missing) {
      return false;
    }
  }
}
