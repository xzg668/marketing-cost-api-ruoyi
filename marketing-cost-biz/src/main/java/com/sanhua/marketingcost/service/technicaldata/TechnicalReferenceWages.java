package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.CostRunCostItemDto;
import com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput.FinanceSalaryPeriod;
import com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput.SalaryLine;
import com.sanhua.marketingcost.entity.CmsCostSourceEffective;
import com.sanhua.marketingcost.entity.QuoteTechSalaryItem;
import com.sanhua.marketingcost.mapper.CmsCostSourceEffectiveMapper;
import com.sanhua.marketingcost.mapper.QuoteTechSalaryItemMapper;
import com.sanhua.marketingcost.service.costing.CmsCompositionReader;
import com.sanhua.marketingcost.service.costing.CmsCostCompositions;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Service;

/** 财务选月以参考成品、核算年度、业务单元和工资类别为范围。 */
@Service
public class TechnicalReferenceWages {
  private final ApprovedReferenceWages approvedWages;
  private final TechnicalDataVersionContentCodec codec;
  private final QuoteTechSalaryItemMapper items;
  private final CmsCostSourceEffectiveMapper sources;
  private final CmsCompositionReader details;

  public TechnicalReferenceWages(TechnicalDataVersionContentCodec codec, QuoteTechSalaryItemMapper items,
      CmsCostSourceEffectiveMapper sources, CmsCompositionReader details, ApprovedReferenceWages approvedWages) {
    this.approvedWages = approvedWages;
    this.codec = codec;
    this.items = items;
    this.sources = sources;
    this.details = details;
  }

  private String reference(QuoteTechSalaryItem item, int year, String unit) {
    if (item == null || item.getSourceReferenceId() == null
        || !item.getSourceReferenceId().startsWith("CMS_SALARY:")) return null;
    var evidence = codec.salaryEvidence(item);
    if (evidence == null || evidence.reference() == null || evidence.cmsItem() == null
        || !Objects.equals(item.getLaborType(), evidence.laborType())
        || evidence.reference().costYear() != year || !unit.equals(evidence.reference().businessUnitType())) return null;
    return evidence.reference().materialNo();
  }

  public String savedReference(Long itemId, Long version, String type, int year, String unit) {
    var item = items.selectById(itemId);
    if (item == null || !Objects.equals(item.getVersionId(), version) || !type.equals(item.getLaborType())) return null;
    return reference(item, year, unit);
  }

  public static boolean confirmed(CmsCostSourceEffective row) {
    return row != null && Integer.valueOf(0).equals(row.getDefaultFlag());
  }

  public SalaryLine resolve(QuoteTechSalaryItem item, int year, String unit) {
    var original = new SalaryLine(item.getId(), item.getLineNo(), item.getLaborType(), item.getAmount());
    String code = reference(item, year, unit);
    if (code == null || code.isBlank()) return original;
    var rows = sources.selectSalarySources(year, unit, List.of(code)).stream()
        .filter(row -> ("SALARY_" + item.getLaborType()).equals(row.getSourceType())).toList();
    if (rows.size() > 1) throw new IllegalStateException("参考成品存在重复生效工资：" + code);
    if ("DIRECT".equals(item.getLaborType())) {
      var approved = approvedWages.find(List.of(code),year,unit).get(code);
      if (approved != null && (rows.isEmpty() || !confirmed(rows.getFirst()) || approved.period().equals(rows.getFirst().getPeriod()))) {
        var amount = approved.amount();
        var detail = new com.sanhua.marketingcost.dto.CostAmountComposition("APPROVED_REFERENCE_WAGE",
            approved.adjustment().mode(),approved.base().toPlainString(),null,approved.adjustment().explanation(approved.base()),
            List.of(new com.sanhua.marketingcost.dto.CostAmountComposition.Source("lp_quote_tech_data_version",
                Long.toString(approved.versionId()),code,approved.period(),"0301",amount.toPlainString())),List.of());
        return new SalaryLine(item.getId(),item.getLineNo(),"DIRECT",amount,
            new FinanceSalaryPeriod(code,approved.period(),null,null,detail));
      }
      // A submitted draft can already be visible for review. Only an approved adjustment enters costing.
      var evidence = codec.salaryEvidence(item);
      if (evidence.directAdjustment()!=null || evidence.reference().approvedDirect()!=null)
        original = new SalaryLine(item.getId(),item.getLineNo(),"DIRECT",evidence.sourceAmount());
    }
    if (rows.isEmpty() || !confirmed(rows.getFirst())) return original;
    var row = rows.getFirst();
    if (row.getAmountYuan() == null || row.getAmountYuan().signum() < 0)
      throw new IllegalStateException("参考成品生效工资金额异常：" + code);
    var dto = new CostRunCostItemDto();
    dto.setComposition(CmsCostCompositions.labor(List.of(row)));
    details.completeCurrent(List.of(dto), unit);
    var period = new FinanceSalaryPeriod(code, row.getPeriod(), row.getId(), row.getConfirmedBy(), dto.getComposition());
    return new SalaryLine(item.getId(), item.getLineNo(), item.getLaborType(), row.getAmountYuan(), period);
  }
}
