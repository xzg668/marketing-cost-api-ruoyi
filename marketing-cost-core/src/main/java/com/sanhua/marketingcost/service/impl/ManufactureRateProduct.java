package com.sanhua.marketingcost.service.impl;

import com.sanhua.marketingcost.dto.CostRunFeeQuery.ManufactureModel;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.support.ManufactureRateMatchSupport;
import java.util.List;
import org.springframework.util.StringUtils;

/** 仅用于制造费用率。保留报价身份，料号没有主档时才按完整型号补查。 */
record ManufactureRateProduct(String quotedCode, MaterialMasterRaw master, boolean byModel) {
  static ManufactureModel query(String code, String model, String organization, String division,
      MaterialMasterRaw byCode) {
    if (byCode != null || !StringUtils.hasText(division) || !StringUtils.hasText(organization)) return null;
    // 老单可能把完整型号填在料号栏。不能把图号或规格生成的核算标识当成型号。
    String value = StringUtils.hasText(model) ? model.trim() : code;
    if (!StringUtils.hasText(value) || value.matches("^(DRAWING|SPEC|MODEL)[:#].*")) return null;
    return new ManufactureModel(value.trim(), organization);
  }

  static List<List<MaterialMasterRaw>> read(List<ManufactureModel> queries, MaterialMasterRawMapper materials) {
    var rows = materials.selectManufactureModels(queries);
    return queries.stream().map(query -> rows.stream()
        .filter(row -> query.organizationCode().equals(row.getOrganizationCode())
            && query.model().equals(row.getMaterialModel().trim())).toList()).toList();
  }

  static ManufactureRateProduct resolve(String code, MaterialMasterRaw byCode, String division,
      ManufactureModel query, java.util.function.Function<ManufactureModel, List<MaterialMasterRaw>> lookup) {
    if (query != null) {
      var matches = lookup.apply(query);
      if (matches.size() == 1) {
        var row = matches.getFirst();
        if (StringUtils.hasText(row.getMaterialCode()) && StringUtils.hasText(row.getProductionDivision())
            && division.trim().equals(row.getProductionDivision().trim()))
          return new ManufactureRateProduct(code, row, true);
      }
    }
    return new ManufactureRateProduct(code, byCode, false);
  }

  String code() {
    return byModel ? master.getMaterialCode().trim() : quotedCode;
  }

  record Series(String matchKey, String modelSource) {}

  /** 预取与实际核算共用成品主档。板换生产分类没有系列前缀时，按完整型号提取系列。 */
  Series series() {
    if (master == null || !StringUtils.hasText(master.getProductionDivision())) return null;
    String division = master.getProductionDivision().trim();
    String prefix = ManufactureRateMatchSupport.categoryPrefix(master.getProductionCategory());
    if (prefix != null) {
      return new Series(ManufactureRateMatchSupport.divisionCategoryKey(division, prefix), null);
    }
    if (!"板换事业部".equals(division)) return null;
    String model = master.getMaterialModel();
    String series = ManufactureRateMatchSupport.categoryPrefix(model);
    if (series == null) return null;
    return new Series(ManufactureRateMatchSupport.divisionCategoryKey(division, series),
        "U9 型号 " + model.trim() + " 对应" + division + " " + series + "系列");
  }

  String source() {
    return "本组织 U9 完整型号 " + master.getMaterialModel().trim() + " 唯一匹配料号 " + code()
        + "，事业部 " + master.getProductionDivision().trim();
  }
}
