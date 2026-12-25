package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.QuoteTechDataVersion;
import com.sanhua.marketingcost.entity.QuoteTechModule;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.mapper.QuoteTechModuleMapper;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Component;

/** 按保存后的实际来源重新核对材料模块。OA 已分派模块保留原经办人及提交范围。 */
@Component
public class TechnicalBomModuleCoverage {
  public static final Set<String> TYPES = Set.of("MANUFACTURING", "AUXILIARY", "SOLDER", "PACKAGE");
  public static final String SOURCE = "TECH_BOM_COVERED";
  private final QuoteTechnicalDataRepository repository;
  private final QuoteTechModuleMapper modules;
  private final TechnicalDataVersionContentCodec content;
  private final OaMessageCodec json;
  private final com.sanhua.marketingcost.service.costing.QuoteItemOemStore oem;
  private final TechnicalDataProductMaterialCheck materialChecks;
  private final TechnicalDataSharedModules shared;

  public TechnicalBomModuleCoverage(QuoteTechnicalDataRepository repository, QuoteTechModuleMapper modules,
      TechnicalDataVersionContentCodec content, OaMessageCodec json,
      com.sanhua.marketingcost.service.costing.QuoteItemOemStore oem, TechnicalDataProductMaterialCheck materialChecks,
      TechnicalDataSharedModules shared) {
    this.shared = shared;
    this.oem = oem;
    this.materialChecks = materialChecks;
    this.repository = repository;
    this.modules = modules;
    this.content = content;
    this.json = json;
  }

  public record Evidence(Long productId, String bomFingerprint) {}

  public static boolean covered(QuoteTechModule module) {
    return module != null && TYPES.contains(module.getModuleType()) && SOURCE.equals(module.getReferenceSourceType())
        && !TechnicalVacuumPower.requested(module.getRequirementReasonCode());
  }

  /** Caller holds task/product/module locks. Never changes an assignee or a frozen module. */
  public void saved(QuoteTechDataVersion draft, TechnicalBomContent bom, LocalDateTime now) {
    String fingerprint = json.dataFingerprint(bom.inputBasis());
    for (var module : repository.lockModules(draft.getProductId())) {
      if (!TYPES.contains(module.getModuleType())
          || !Set.of("PENDING", "NOT_REQUIRED", "EDITING", "READY", "RETURNED").contains(module.getModuleStatus())) continue;
      if (!bom.ready() && ("MANUFACTURING".equals(module.getModuleType())
          || !bom.classificationsKnown() && !"AUXILIARY".equals(module.getModuleType()))) continue;
      var fact = independentFact(bom, module.getModuleType(), fingerprint, now);
      if (fact != null && fact.availability() != TechnicalDataAvailability.MISSING
          && fact.availability() != TechnicalDataAvailability.AVAILABLE) {
        if (module.getAssigneeUserId() == null) {
          var error = new TechnicalDataModuleRequirement(module.getModuleType(),false,fact.reasonCode(),
              fact.reason(),fact.availability(),fact.sourceReference(),now);
          if (modules.refreshRequirement(module.getId(),module.getRowVersion(),error,"PENDING") != 1)
            throw conflict("材料资料已变化，请刷新后保存");
        }
        continue;
      }
      var missing = fact != null && fact.availability() == TechnicalDataAvailability.MISSING
          || "PACKAGE".equals(module.getModuleType()) && !completePackaging(bom);
      if (TechnicalVacuumPower.requested(module.getRequirementReasonCode())
          && (fact == null || !TechnicalVacuumPower.CMS_INCLUDED.equals(fact.reasonCode()))) {
        if (!"AUXILIARY".equals(module.getModuleType()) || TechnicalVacuumPower.AUX_RETAINED.equals(module.getRequirementReasonCode())) continue;
        // 本次 BOM 采用的辅料没有 CMS 电费，独立的用电选择仍由原技术员办理。
        var s = bom.scope();
        if (missing) {
          var owner = shared.find(new TechnicalDataSharedModules.Scope(bom.product().code(),
              s.oaFormItemId(), s.businessUnit(), s.priceOrgCode(), s.accountingMonth()), "AUXILIARY");
          if (owner != null && owner.productId() != draft.getProductId()) missing = false;
        }
        var next = TechnicalVacuumPower.missing(missing, bom.product().model(), now);
        if (!next.reasonCode().equals(module.getRequirementReasonCode())) {
          if (modules.refreshRequirement(module.getId(), module.getRowVersion(), next,
              module.getCurrentVersionId() == null ? "PENDING" : "EDITING") != 1)
            throw conflict("辅料来源已变化，请刷新并核实真空炉用电");
        }
        continue;
      }
      if (missing) {
        String message = fact == null ? "当前BOM不再包含完整包装，请核对保留的包装输入" : fact.reason();
        if (module.getAssigneeUserId() == null) {
          if (module.getCurrentVersionId() != null && !covered(module) && "READY".equals(module.getModuleStatus())
              && Integer.valueOf(1).equals(module.getRequiredFlag())) continue;
          var requirement=new TechnicalDataModuleRequirement(module.getModuleType(),true,fact == null ? "PACKAGE_SOURCE_MISSING" : fact.reasonCode(),
              message,TechnicalDataAvailability.MISSING,fact == null ? fingerprint : fact.sourceReference(),now);
          if(modules.refreshRequirement(module.getId(),module.getRowVersion(),requirement,
              module.getCurrentVersionId()==null?"PENDING":"EDITING")!=1) throw conflict("材料资料已变化，请刷新后保存");
          continue;
        }
        if (covered(module)) {
          module.setModuleStatus("EDITING");
          module.setReferenceSourceType(null);
          module.setLastValidationCode(null);
          module.setLastValidationMessage(message);
          if (repository.updateModule(module,module.getRowVersion(),now)!=1) throw conflict("材料资料已变化，请刷新后保存");
        }
        continue;
      }
      if (module.getAssigneeUserId() == null) {
        var requirement = new TechnicalDataModuleRequirement(module.getModuleType(), false,
            fact == null ? "TECH_BOM_MATERIALS_AVAILABLE" : fact.reasonCode(),
            fact == null ? "已有（来自BOM），无需重复补录" : fact.reason(), TechnicalDataAvailability.AVAILABLE,
            fact == null ? fingerprint : fact.sourceReference(), now);
        if (modules.refreshRequirement(module.getId(), module.getRowVersion(), requirement, "NOT_REQUIRED") != 1)
          throw conflict("BOM相关资料已变化，请刷新后保存");
        continue;
      }
      if (!Integer.valueOf(1).equals(module.getRequiredFlag())) continue;
      module.setEntryMode("REFERENCE");
      module.setModuleStatus("READY");
      module.setCurrentVersionId(draft.getId());
      module.setReferenceSourceType(SOURCE);
      module.setReferenceSourceId(draft.getProductId().toString());
      module.setReferenceSourceVersion(draft.getId().toString());
      module.setReferenceFingerprint(fingerprint);
      module.setReferenceSnapshotJson(json.write(new Evidence(draft.getProductId(), fingerprint)));
      module.setReferencedAt(now);
      module.setLastValidationCode(SOURCE);
      module.setLastValidationMessage(fact == null ? "已有（来自BOM）；保留本人原待办，提交时确认该BOM依据，无需再填材料明细" : fact.reason());
      if (modules.coverByMaterialSource(module, now) != 1)
        throw conflict("原办理人的BOM资料已变化，请刷新后保存");
    }
  }

  public List<String> issues(QuoteTechModule covered, List<QuoteTechModule> all) {
    var source = all.stream().filter(row -> "DRAWING_BOM".equals(row.getModuleType())).findFirst().orElse(null);
    if (!covered(covered) || source == null || source.getCurrentVersionId() == null
        || !Set.of("READY", "RETURNED", "FROZEN", "SUBMITTED", "APPROVED").contains(source.getModuleStatus()))
      return List.of("完整BOM尚未校验保存，请先处理BOM补录");
    var version = repository.findVersion(source.getCurrentVersionId()).orElseThrow();
    var bom = content.technicalBom(version);
    var fact = bom != null ? independentFact(bom, covered.getModuleType(), covered.getReferenceFingerprint(), bom.checkedAt()) : null;
    if (fact != null && fact.availability() != TechnicalDataAvailability.AVAILABLE) return List.of(fact.reason());
    if (!Objects.equals(version.getProductId(), covered.getProductId()) || bom == null
        || "PACKAGE".equals(covered.getModuleType()) && !completePackaging(bom)
        || !Objects.equals(covered.getReferenceFingerprint(), json.dataFingerprint(bom.inputBasis()))
        || !content.sameSourceEvidence(json.read(covered.getReferenceSnapshotJson()),
            json.read(json.write(new Evidence(covered.getProductId(), covered.getReferenceFingerprint())))))
      return List.of("引用的完整BOM已变化，请先保存BOM并重新提交受影响板块");
    return List.of();
  }

  private TechnicalDataSourceFact independentFact(TechnicalBomContent bom, String type, String reference, LocalDateTime now) {
    if (!"AUXILIARY".equals(type) && !"SOLDER".equals(type)) return null;
    var s = bom.scope();
    var option = oem.forItem(s.oaFormItemId());
    if (option.enabled() && ("SOLDER".equals(type) || !option.auxiliaryRequired())) return null;
    var context = new com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext(null,s.oaFormItemId(),s.oaNo(),
        s.accountingMonth(),s.businessUnit(),s.costingProductCode(),bom.product().name(),bom.product().specification(),
        bom.product().model(),s.priceOrgCode(),s.materialOrgCode(),null,now);
    return "AUXILIARY".equals(type) ? materialChecks.auxiliary(context, bom) : materialChecks.completeSolder(context, bom, reference);
  }

  private static boolean completePackaging(TechnicalBomContent bom) {
    // Resolved categories are part of the validated BOM. Use the same path-aware
    // packaging structure rule as the current-input check, including repeated nodes.
    var codes=bom.nodes().stream().filter(node -> "包装组件".equals(node.categoryName()))
        .map(TechnicalBomContent.Node::resolvedMaterialCode).collect(java.util.stream.Collectors.toSet());
    if(codes.isEmpty()) return false;
    var rows=TechnicalBomPreparationSource.rows(bom,0L,"TB:COVERAGE",bom.checkedAt());
    var nodes=rows.stream().map(row -> new TechnicalDataPackageStructure.Node(row.getMaterialCode(),
        row.getParentCode(),row.getPath(),row.getLevel(),row.getPriceOrgCode())).toList();
    return TechnicalDataPackageStructure.missingParents(nodes,codes).isEmpty();
  }

  private TechnicalDataTaskException conflict(String message) {
    return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT, message);
  }
}
