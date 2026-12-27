package com.sanhua.marketingcost.service.costing;

import com.sanhua.marketingcost.dto.AuxCostItemDto;
import com.sanhua.marketingcost.dto.CostAmountComposition.Source;
import com.sanhua.marketingcost.entity.CmsCostSourceEffective;
import java.math.*;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.beans.BeanUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Deduct only the changed material's OWN CMS paths from the adopted product, period and subject. */
@Service
public class CmsShapeCostAdjustment {
  private static final Pattern NODE=Pattern.compile("(?:^|→)([^()→;；]+)\\(×[^()]+\\)");
  private static final Pattern VALUE=Pattern.compile("\\((-?\\d+(?:\\.\\d+)?)\\)$");
  private final JdbcTemplate jdbc;
  public CmsShapeCostAdjustment(JdbcTemplate jdbc) { this.jdbc=jdbc; }
  public record Adjustment(BigDecimal amount,List<Map<String,String>> rows) {}

  public CmsCostSourceEffective salary(CmsCostSourceEffective source,String unit,Map<String,BigDecimal> changes) {
    if (changes.isEmpty() || ("cms_plan_cost_raw".equals(source.getSourceTable())
        && source.getAmountYuan() != null && source.getAmountYuan().signum() == 0)) return source;
    String fee = "SALARY_INDIRECT".equals(source.getSourceType()) ? "间接工资" : "直接工资";
    var selected = new Source(source.getSourceTable(), source.getSourceRowIds(), source.getParentCode(),
        source.getPeriod(), source.getSubjectCode(), CmsCostCompositions.number(source.getAmountYuan()));
    var adjustment = read(fee, selected, unit, changes, null);
    if(adjustment.amount().signum()==0) return source;
    if(source.getAmountYuan()==null || adjustment.amount().compareTo(source.getAmountYuan())>0)
      throw CmsCostIssue.shape(source.getParentCode(), fee, "应扣金额超过工资总额");
    var copy=new CmsCostSourceEffective();BeanUtils.copyProperties(source,copy);
    copy.setAmountYuan(source.getAmountYuan().subtract(adjustment.amount()));
    copy.setShapeExcludedAmount(adjustment.amount());copy.setShapeExclusionRows(adjustment.rows());
    return copy;
  }

  public AuxCostItemDto auxiliary(AuxCostItemDto source,String unit,Map<String,BigDecimal> changes) {
    if(changes.isEmpty() || !"CMS_EFFECTIVE".equals(source.getSource())) return source;
    String fee = "0202".equals(source.getAuxSubjectCode()) ? "表面处理费（辅料）"
        : Objects.requireNonNullElse(source.getAuxSubjectName(), "辅料费");
    var selected = CmsCostCompositions.auxiliary(source).sources().getFirst();
    var adjustment = read(fee, selected, unit, changes, source);
    if(adjustment.amount().signum()==0) return source;
    if(source.getUnitPrice()==null || adjustment.amount().compareTo(source.getUnitPrice())>0)
      throw CmsCostIssue.shape(source.getMaterialCode(), fee, "应扣金额超过该项费用总额");
    var copy=new AuxCostItemDto();BeanUtils.copyProperties(source,copy);
    copy.setUnitPrice(source.getUnitPrice().subtract(adjustment.amount()));
    copy.setShapeExcludedAmount(adjustment.amount());copy.setShapeExclusionRows(adjustment.rows());
    copy.setExclusionEvidence(Objects.toString(source.getExclusionEvidence(),"")+"；形态切换按料号剔除CMS辅料 "
        +adjustment.amount().toPlainString()+" 元（上浮前）");
    return copy;
  }

  private Adjustment read(String fee, Source source, String unit, Map<String,BigDecimal> changes, AuxCostItemDto auxiliary) {
    String parent = source.parentCode();
    var surfacePaths = auxiliary == null ? null : auxiliary.getExcludedSurfacePaths();
    // 旧凭据只有展示文字，仍用于避免重复扣费，不从文字提取金额。
    var legacyEvidence = auxiliary != null && surfacePaths == null ? auxiliary.getExclusionEvidence() : null;
    var match = new CmsCostDetails(jdbc, unit, List.of(source)).match(source);
    if (match.issue() != null) throw CmsCostIssue.shape(parent, fee, match.issue());
    var total = BigDecimal.ZERO;
    var details = new ArrayList<Map<String,String>>();
    for (var row : match.rows()) {
      String raw=Objects.toString(row.get("path"),"");
      var paths=Arrays.stream(raw.split("[;；]")).map(String::trim).filter(s -> !s.isEmpty()).toList();
      if(paths.isEmpty()) throw CmsCostIssue.shape(parent, fee, "明细未列出对应零件");
      BigDecimal all=BigDecimal.ZERO,selected=BigDecimal.ZERO;
      BigDecimal surfaceCents = BigDecimal.ZERO;
      var selectedPaths=new ArrayList<String>();
      for(String path:paths) {
        var value=VALUE.matcher(path);
        if(!value.find()) throw CmsCostIssue.shape(parent, fee, "明细缺少工时或金额");
        var contribution=new BigDecimal(value.group(1));all=all.add(contribution);
        if (surfacePaths != null && surfacePaths.contains(path)) {
          surfaceCents = surfaceCents.add(contribution);
          continue;
        }
        if (legacyEvidence != null && legacyEvidence.contains(path)) continue;
        var material=NODE.matcher(path);String owner=null;
        while(material.find()) owner=material.group(1).trim();
        if(owner!=null && changes.containsKey(owner)) {
          selected=selected.add(contribution);selectedPaths.add(path);
        }
      }
      if(selectedPaths.isEmpty()) continue;
      var amount=(BigDecimal)row.get("yuan");
      if(amount==null || all.signum()==0 && amount.signum()!=0)
        throw CmsCostIssue.shape(parent, fee, "明细缺少可分摊金额");
      BigDecimal excluded = shapeShare(amount, all, selected, surfaceCents);
      total=total.add(excluded);
      var detail=new LinkedHashMap<String,String>();
      detail.put("sourceTable",source.table());detail.put("sourceId",row.get("id").toString());
      detail.put("parentCode",parent);detail.put("period",source.period());detail.put("path",String.join("；",selectedPaths));
      detail.put("excludedAmountYuan",excluded.toPlainString());detail.put("originalAmountYuan",amount.toPlainString());
      detail.put("changedMaterials",changes.toString());
      detail.put("note","形态切换：仅剔除路径中直接归属改动料号的CMS工资／辅料；路径已含用量");
      details.add(Collections.unmodifiableMap(detail));
    }
    return new Adjustment(total,List.copyOf(details));
  }

  private static BigDecimal shapeShare(BigDecimal amount, BigDecimal all, BigDecimal selected, BigDecimal surfaceCents) {
    if (all.signum() == 0) return BigDecimal.ZERO;
    // 同一条 0202 明细按应扣路径合计转元，再减去本行已扣的基座金额。不同明细不互借尾差。
    if (surfaceCents.signum() != 0 && CmsCostAmounts.toYuan(all).compareTo(amount) == 0) {
      return CmsCostAmounts.toYuan(surfaceCents.add(selected)).subtract(CmsCostAmounts.toYuan(surfaceCents));
    }
    // 工资工时、单独形态扣费及路径合计与原额不同的明细仍按原行金额分摊。路径已含用量。
    return amount.multiply(selected).divide(all, 6, RoundingMode.HALF_UP);
  }
}
