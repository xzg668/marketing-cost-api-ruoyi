package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.CmsCostSourceEffective;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSalaryCmsSource;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.mapper.CmsCostSourceEffectiveMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.TechnicalDataSalaryReferenceMapper;
import com.sanhua.marketingcost.service.costing.CmsSourcePeriod;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSalaryContent;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Repository;

/** 读取当前生效工资，发布信号只用于更新生效表。 */
@Repository
@org.springframework.context.annotation.Import({com.sanhua.marketingcost.service.impl.CmsPlanEligibilityServiceImpl.class, ApprovedReferenceWages.class})
public class TechnicalDataSalarySourceQuery {
  @org.springframework.beans.factory.annotation.Autowired
  private ApprovedReferenceWages approvedWages;
  private final CmsCostSourceEffectiveMapper sources;
  private final TechnicalDataSalaryReferenceMapper search;
  private final MaterialMasterRawMapper materials;
  private final OaMessageCodec json;
  private final com.sanhua.marketingcost.service.CmsPlanEligibilityService plans;

  public TechnicalDataSalarySourceQuery(CmsCostSourceEffectiveMapper sources,
      TechnicalDataSalaryReferenceMapper search, MaterialMasterRawMapper materials, OaMessageCodec json,
      com.sanhua.marketingcost.service.CmsPlanEligibilityService plans) {
    this.plans = plans;
    this.sources = sources;
    this.search = search;
    this.materials = materials;
    this.json = json;
  }

  public List<TechnicalDataSalaryCmsSource> searchReferences(
      QuoteTechTask task, QuoteTechProduct product, String keyword, String entryMode, boolean preferExact) {
    if (keyword == null || keyword.isBlank() || keyword.trim().length() > 100) {
      throw new IllegalArgumentException("请输入 1—100 字的参考成品料号、名称或型号");
    }
    int year = YearMonth.parse(product.getAccountingMonth()).getYear();
    String org = materialOrg(task), unit = task.getBusinessUnitType();
    List<String> codes = preferExact ? search.exactProducts(keyword.trim(), org, unit, year) : List.of();
    if (codes.isEmpty()) codes = search.searchProducts(keyword.trim(), org, unit, year);
    if (codes.size() > 100) throw new IllegalArgumentException("参考成品较多，请输入更具体的查询条件");
    return references(task, product, codes, entryMode);
  }

  public TechnicalDataSalaryCmsSource requireReference(QuoteTechTask task, QuoteTechProduct product,
      String code, String fingerprint, String entryMode) {
    var source = currentReference(task, product, code, entryMode);
    if (!Objects.equals(source.fingerprint(), fingerprint)
        && !Objects.equals(json.canonicalHash(withFingerprint(source, null)), fingerprint)) throw new TechnicalDataTaskException(
        TechnicalDataTaskErrorCode.VERSION_CONFLICT, "CMS 工资来源已变化，请重新查询；本次选择仍保留");
    return source;
  }

  TechnicalDataSalaryCmsSource currentReference(QuoteTechTask task, QuoteTechProduct product, String code, String entryMode) {
    if (code == null || code.isBlank() || code.trim().length() > 64) throw new IllegalArgumentException("请选择工资参考成品");
    var source = references(task, product, List.of(code.trim()), entryMode).getFirst();
    if (!source.issues().isEmpty()) throw new IllegalArgumentException(String.join("；", source.issues()));
    return source;
  }

  private List<TechnicalDataSalaryCmsSource> references(QuoteTechTask task, QuoteTechProduct product,
      List<String> codes, String entryMode) {
    if (!Set.of("REFERENCE", "UPLOAD").contains(Objects.toString(entryMode, ""))) throw new IllegalArgumentException("工资录入方式无效");
    if (codes.isEmpty()) return List.of();
    int year = YearMonth.parse(product.getAccountingMonth()).getYear();
    var rows = sources.selectSalarySources(year, task.getBusinessUnitType(), codes);
    var masters = materials.selectByLatestBatchAndCodes(codes, null, materialOrg(task));
    var approved = "REFERENCE".equals(entryMode) ? approvedWages.find(codes,year,task.getBusinessUnitType()) : java.util.Map.<String,TechnicalDataSalaryContent.ApprovedDirect>of();
    return codes.stream().map(code -> {
      var issues = new ArrayList<String>();
      boolean upload = "UPLOAD".equals(entryMode);
      var direct = upload ? null : item(rows, code, "DIRECT", year, true, issues);
      var indirect = item(rows, code, "INDIRECT", year, upload, issues);
      var found = masters.stream().filter(row -> code.equalsIgnoreCase(row.getMaterialCode())).toList();
      if (found.size() > 1) issues.add("参考成品存在多个有效料品档案，请核实公共资料");
      var master = found.size() == 1 ? found.getFirst() : null;
      var adopted = approved.get(code);
      if (adopted != null && rows.stream().anyMatch(row -> code.equalsIgnoreCase(row.getParentCode())
          && "SALARY_DIRECT".equals(row.getSourceType()) && TechnicalReferenceWages.confirmed(row)
          && !approved.get(code).period().equals(row.getPeriod()))) adopted=null;
      var unsigned = new TechnicalDataSalaryCmsSource(code, master == null ? null : master.getMaterialName(),
          master == null ? null : master.getMaterialModel(), year, task.getBusinessUnitType(), null, direct, indirect, issues, adopted);
      return selection(unsigned);
    }).toList();
  }

  /** ETL 重导会替换原表行号。校验本次采用的工资，实际行号仍随查询结果和保存快照留存。 */
  TechnicalDataSalaryCmsSource selection(TechnicalDataSalaryCmsSource source) {
    var basis = new TechnicalDataSalaryCmsSource(source.materialNo(), source.name(), source.model(),
        source.costYear(), source.businessUnitType(), null, wage(source.direct()), wage(source.indirect()),
        source.issues(), source.approvedDirect());
    return withFingerprint(source, json.dataFingerprint(basis));
  }

  private static TechnicalDataSalaryCmsSource.Item wage(TechnicalDataSalaryCmsSource.Item item) {
    if (item == null) return null;
    return new TechnicalDataSalaryCmsSource.Item(null, item.laborType(), item.subjectCode(), item.subjectName(),
        item.sourcePeriod(), item.sourceTable(), null, item.amountYuan());
  }

  private static TechnicalDataSalaryCmsSource withFingerprint(TechnicalDataSalaryCmsSource source, String fingerprint) {
    return new TechnicalDataSalaryCmsSource(source.materialNo(), source.name(), source.model(), source.costYear(),
        source.businessUnitType(), fingerprint, source.direct(), source.indirect(), source.issues(), source.approvedDirect());
  }

  private TechnicalDataSalaryCmsSource.Item item(List<CmsCostSourceEffective> sources, String code,
      String laborType, int year, boolean required, List<String> issues) {
    var rows = sources.stream().filter(row -> code.equalsIgnoreCase(row.getParentCode())
        && ("SALARY_" + laborType).equals(row.getSourceType())).toList();
    String label = "DIRECT".equals(laborType) ? "直接人工工资" : "辅助人员工资";
    if (rows.isEmpty() && !required) return null;
    if (rows.size() != 1) {
      issues.add(rows.isEmpty() ? "参考成品缺少" + label : "参考成品的" + label + "存在重复生效来源");
      return null;
    }
    var row = rows.getFirst();
    if (row.getAmountYuan() == null || row.getAmountYuan().signum() < 0) issues.add(label + "金额为空或小于零");
    if (blank(row.getSubjectCode()) || blank(row.getSubjectName()) || blank(row.getSourceTable()) || blank(row.getSourceRowIds())) {
      issues.add(label + "缺少科目或原始来源，请核实公共资料");
    }
    try {
      if (!CmsSourcePeriod.contains(year, YearMonth.parse(row.getPeriod()))) {
        issues.add(label + "来源期间超出本核算年度的 CMS 取数范围");
      }
    } catch (RuntimeException exception) { issues.add(label + "来源期间无效"); }
    return new TechnicalDataSalaryCmsSource.Item(row.getId(), laborType, row.getSubjectCode(), row.getSubjectName(),
        row.getPeriod(), row.getSourceTable(), row.getSourceRowIds(), row.getAmountYuan());
  }

  private static boolean blank(String value) { return value == null || value.isBlank(); }
  private static String materialOrg(QuoteTechTask task) { return MaterialOrganization.fromPriceOrgCode(task.getApplicableOrgCode()).getCode(); }

  public List<String> unapprovedHours(String code, int year, String unit) {
    return plans.checkEligibility(List.of(code), CmsSourcePeriod.months(year), unit).values().stream()
        .filter(plan -> plan.getSourcePlanRawId() != null && !plan.isDirectLaborAllowed())
        .map(plan -> plan.getPeriod()).sorted().toList();
  }

  public List<CmsCostSourceEffective> read(String productCode, int year, String businessUnit) {
    return sources.selectSalarySources(year, businessUnit, List.of(productCode));
  }
}
