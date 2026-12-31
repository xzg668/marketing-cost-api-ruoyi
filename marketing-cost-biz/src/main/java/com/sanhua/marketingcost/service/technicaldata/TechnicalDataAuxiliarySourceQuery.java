package com.sanhua.marketingcost.service.technicaldata;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataAuxiliaryCmsSource;
import com.sanhua.marketingcost.dto.CostAmountComposition.Source;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataAuxiliaryContent.CmsEvidence;
import com.sanhua.marketingcost.mapper.AuxCostItemMapper;
import com.sanhua.marketingcost.service.costing.CmsCompositionReader;
import com.sanhua.marketingcost.service.costing.SinteredBaseSurfaceCosts;
import com.sanhua.marketingcost.entity.CmsCostSourceEffective;
import java.math.BigDecimal;
import java.util.Map;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.mapper.CmsCostSourceEffectiveMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.TechnicalDataAuxiliaryReferenceMapper;
import java.time.YearMonth;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** 以选中的参考成品读取 CMS 生效科目，完整来源用于保存和送审时复核。 */
@Service
public class TechnicalDataAuxiliarySourceQuery {
  private final TechnicalDataAuxiliaryReferenceMapper search;
  private final CmsCostSourceEffectiveMapper cms;
  private final MaterialMasterRawMapper materials;
  private final OaMessageCodec json;
  private final AuxCostItemMapper auxiliaries;
  private final CmsCompositionReader compositions;

  public TechnicalDataAuxiliarySourceQuery(TechnicalDataAuxiliaryReferenceMapper search,
      CmsCostSourceEffectiveMapper cms, MaterialMasterRawMapper materials, OaMessageCodec json,
      AuxCostItemMapper auxiliaries, CmsCompositionReader compositions) {
    this.auxiliaries = auxiliaries; this.compositions = compositions;
    this.search = search; this.cms = cms; this.materials = materials; this.json = json;
  }

  public List<TechnicalDataAuxiliaryCmsSource> search(QuoteTechTask task, QuoteTechProduct product, String keyword, boolean preferExact) {
    if (keyword == null || keyword.isBlank() || keyword.trim().length() > 100) throw new IllegalArgumentException("请输入 1—100 字的成品料号、名称或型号");
    String org = MaterialOrganization.fromPriceOrgCode(task.getApplicableOrgCode()).getCode();
    String unit = task.getBusinessUnitType(), month = product.getAccountingMonth();
    int year = YearMonth.parse(month).getYear();
    List<String> codes = preferExact ? search.exactProducts(keyword.trim(), org, unit, year, month) : List.of();
    if (codes.isEmpty()) codes = search.searchProducts(keyword.trim(), org, unit, year, month);
    if (codes.size() > 100) throw new IllegalArgumentException("参考成品较多，请输入更具体的查询条件");
    return read(task, product, codes);
  }

  public TechnicalDataAuxiliaryCmsSource require(QuoteTechTask task, QuoteTechProduct product, String code, String fingerprint) {
    var source = current(task, product, code);
    if (!Objects.equals(source.fingerprint(), fingerprint) && !legacyFingerprint(source, fingerprint)) throw new TechnicalDataTaskException(
        TechnicalDataTaskErrorCode.VERSION_CONFLICT, "CMS 辅料来源已变化，请重新查询；本次输入仍保留");
    return source;
  }

  // 旧草稿的指纹不含剔除凭据。仍须逐项核对当时的来源、原金额和期间。
  private boolean legacyFingerprint(TechnicalDataAuxiliaryCmsSource source, String fingerprint) {
    if (source.items().stream().noneMatch(item -> item.surface() != null)) return false;
    var legacy = new TechnicalDataAuxiliaryCmsSource(source.materialNo(), source.name(), source.model(),
        source.accountingMonth(), source.businessUnitType(), null,
        source.items().stream().map(item -> item.withSurface(null)).toList());
    return Objects.equals(json.canonicalHash(legacy), fingerprint);
  }

  /** 老补录只有原额。仅在未人工改价时，按所引成品和原期间补核，绝不改写审批记录。 */
  public CmsEvidence reviewed(String unit, CmsEvidence saved, BigDecimal input) {
    var item = saved.item();
    if (item.surface() != null || !"0202".equals(item.subjectCode()) || input == null
        || input.compareTo(item.sourceAmount()) != 0) return saved;
    var key = surfaceSource(saved.materialNo(), item.sourcePeriod(), item.sourceAmount(), null);
    var reference = SinteredBaseSurfaceCosts.references(unit, List.of(key), auxiliaries, compositions).get(key);
    return new CmsEvidence(saved.materialNo(), saved.name(), saved.model(), saved.fingerprint(), item.withSurface(reference));
  }

  private static Source surfaceSource(String product, String period, BigDecimal amount, String ids) {
    return new Source("cms_product_subject_cost_raw", ids, product, period, "0202", amount.toPlainString());
  }

  TechnicalDataAuxiliaryCmsSource current(QuoteTechTask task, QuoteTechProduct product, String code) {
    if (code == null || code.isBlank() || code.trim().length() > 64) throw new IllegalArgumentException("请选择参考成品");
    var source = read(task, product, List.of(code.trim())).getFirst();
    if (source.items().isEmpty()) throw new IllegalArgumentException("参考成品在本年度、本业务单元及核算月份没有可用辅料科目");
    for (var item : source.items()) {
      if (item.surface() != null && item.surface().issue() != null) throw new IllegalArgumentException(item.surface().issue());
      if (item.subjectCode() == null || item.subjectCode().isBlank() || item.subjectName() == null || item.subjectName().isBlank()) {
        throw new IllegalArgumentException("CMS 辅料来源缺少科目编码或名称，请先核实公共资料");
      }
      if (item.sourceAmount() == null || item.sourceAmount().signum() < 0) throw new IllegalArgumentException("CMS 辅料来源金额为空或小于零，请核实公共资料");
    }
    return source;
  }

  private List<TechnicalDataAuxiliaryCmsSource> read(QuoteTechTask task, QuoteTechProduct product, List<String> codes) {
    if (codes.isEmpty()) return List.of();
    var values = cms.selectList(Wrappers.<CmsCostSourceEffective>lambdaQuery()
        .in(CmsCostSourceEffective::getParentCode, codes).eq(CmsCostSourceEffective::getSourceType, "AUX_SUBJECT")
        .eq(CmsCostSourceEffective::getCostYear, YearMonth.parse(product.getAccountingMonth()).getYear())
        .eq(CmsCostSourceEffective::getBusinessUnitType, task.getBusinessUnitType())
        .le(CmsCostSourceEffective::getPeriod, product.getAccountingMonth())
        .and(q -> q.isNull(CmsCostSourceEffective::getSubjectName).or().apply("TRIM(subject_name) <> {0}", "包装辅料"))
        .orderByAsc(CmsCostSourceEffective::getSubjectCode, CmsCostSourceEffective::getId));
    var keys = values.stream().filter(row -> "0202".equals(row.getSubjectCode()) && row.getAmountYuan() != null)
        .collect(Collectors.toMap(CmsCostSourceEffective::getId, row -> surfaceSource(row.getParentCode(),
            row.getPeriod(), row.getAmountYuan(), row.getSourceRowIds())));
    var checked = SinteredBaseSurfaceCosts.references(task.getBusinessUnitType(), keys.values(), auxiliaries, compositions);
    var subjects = values.stream().collect(Collectors.groupingBy(CmsCostSourceEffective::getParentCode,
        () -> new TreeMap<>(String.CASE_INSENSITIVE_ORDER), Collectors.toList()));
    var masters = materials.selectByLatestBatchAndCodes(codes, null,
        MaterialOrganization.fromPriceOrgCode(task.getApplicableOrgCode()).getCode()).stream()
        .collect(Collectors.groupingBy(MaterialMasterRaw::getMaterialCode,
            () -> new TreeMap<>(String.CASE_INSENSITIVE_ORDER), Collectors.toList()));
    return codes.stream().map(code -> source(task, product, code, subjects.getOrDefault(code, List.of()),
        masters.getOrDefault(code, List.of()), keys, checked)).toList();
  }

  private TechnicalDataAuxiliaryCmsSource source(QuoteTechTask task, QuoteTechProduct product, String code,
      List<CmsCostSourceEffective> values, List<MaterialMasterRaw> found, Map<Long, Source> keys,
      Map<Source, SinteredBaseSurfaceCosts.Reference> checked) {
    var items = values.stream().map(row -> new TechnicalDataAuxiliaryCmsSource.Item(row.getId(), row.getSubjectCode(),
        row.getSubjectName(), row.getPeriod(), row.getAmountYuan(),
        keys.containsKey(row.getId()) ? checked.get(keys.get(row.getId())) : null)).toList();
    if (found.size() > 1) throw new IllegalStateException("参考成品存在多个有效料品档案，请先核实公共资料");
    var material = found.isEmpty() ? null : found.getFirst();
    var unsigned = new TechnicalDataAuxiliaryCmsSource(code, material == null ? null : material.getMaterialName(),
        material == null ? null : material.getMaterialModel(), product.getAccountingMonth(), task.getBusinessUnitType(), null, items);
    return new TechnicalDataAuxiliaryCmsSource(unsigned.materialNo(), unsigned.name(), unsigned.model(), unsigned.accountingMonth(),
        unsigned.businessUnitType(), json.canonicalHash(unsigned), items);
  }
}
