package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import java.util.*;
import org.springframework.stereotype.Component;

/** Scope-bound saved structure facts. This never grants approval or reads another product's draft. */
@Component
public class TechnicalBomSavedSourceQuery {
  private final QuoteTechnicalDataRepository repository;
  private final TechnicalDataTaskRepository tasks;
  private final TechnicalDataVersionContentCodec codec;
  private final OaMessageCodec json;
  private final TechnicalDataSharedModules shared;
  private final TechnicalBomAbsenceQuery absence;
  public TechnicalBomSavedSourceQuery(QuoteTechnicalDataRepository repository,TechnicalDataTaskRepository tasks,
      TechnicalDataVersionContentCodec codec,OaMessageCodec json,TechnicalDataSharedModules shared,TechnicalBomAbsenceQuery absence) {
    this.repository=repository; this.tasks=tasks; this.codec=codec; this.json=json;
    this.shared=shared; this.absence=absence;
  }
  public record Saved(QuoteTechTask task,QuoteTechProduct product,QuoteTechModule module,QuoteTechDataVersion version,
      TechnicalBomContent bom,String fingerprint) {}
  public Saved read(QuoteBomReadContext context) {
    return find(context,false);
  }

  /** 仅供补录检查，调用方仍需核实该办理人可见的版本。 */
  Saved forInspection(QuoteBomReadContext context) {
    return find(context,true);
  }

  private Saved find(QuoteBomReadContext context, boolean includePending) {
    var scope=TechnicalDataSharedModules.Scope.of(context);
    var owner=shared.find(scope,"DRAWING_BOM");
    boolean foreign=owner!=null && !scope.current(owner);
    // 跨报价只读已生效来源，原草稿和未送审版本仅供原产品核实。
    var product=foreign ? repository.findProduct(owner.productId()).orElseThrow()
        : repository.findActiveProduct(context.oaFormItemId(),context.accountingMonth()).orElse(null);
    if(product==null) return null;
    var module=tasks.findModules(product.getId()).stream().filter(row->"DRAWING_BOM".equals(row.getModuleType())).findFirst().orElse(null);
    if(module==null||module.getCurrentVersionId()==null) return null;
    var version=repository.findVersion(module.getCurrentVersionId()).orElseThrow(()->new IllegalStateException("BOM补录版本不存在"));
    var bom=codec.technicalBom(version); if(bom==null) return null;
    var task=repository.findTask(product.getTaskId()).orElseThrow();
    if(foreign) {
      if(!Objects.equals(module.getId(),owner.moduleId())||!Objects.equals(owner.versionId(),version.getId())
          || !TechnicalDataSubmissionState.submitted(version.getVersionStatus())
          || !Objects.equals(product.getOaFormItemId(),owner.quoteItemId())
          || !Objects.equals(task.getId(),owner.taskId()) || !scope.material().equals(product.getMaterialNo().trim())) {
        throw new IllegalStateException("完整BOM与生效资料归属不一致");
      }
      // 图库拒绝请求时，只允许本产品的办理人主动补录，不能自动借用其他单的 BOM。
      if(!"MISSING".equals(absence.read(context).state())) return null;
    } else if(!Objects.equals(task.getOaFormId(),context.oaFormId())||!Objects.equals(task.getOaNo(),context.oaNo())) {
      throw new IllegalStateException("完整BOM不属于本次报价产品、月份或组织");
    }
    if(!Objects.equals(version.getProductId(),product.getId())||!Integer.valueOf(1).equals(task.getActiveFlag())
        ||!Objects.equals(task.getBusinessUnitType(),context.businessUnitType())||!Objects.equals(task.getApplicableOrgCode(),context.priceOrgCode())
        ||bom.scope()==null||!Objects.equals(bom.scope().oaNo(),task.getOaNo())
        ||!Objects.equals(bom.scope().businessUnit(),context.businessUnitType())||!Objects.equals(bom.scope().oaFormItemId(),product.getOaFormItemId())
        ||!Objects.equals(bom.scope().accountingMonth(),product.getAccountingMonth())||!Objects.equals(bom.scope().priceOrgCode(),context.priceOrgCode())
        ||!Objects.equals(bom.scope().materialOrgCode(),context.materialOrganizationCode())||!Objects.equals(bom.scope().costingProductCode(),context.productCode()))
      throw new IllegalStateException("完整BOM不属于本次报价产品、月份或组织");
    if (!foreign && "DRAFT".equals(version.getVersionStatus()) && !bom.ready())
      return includePending && "EDITING".equals(module.getModuleStatus())
          ? new Saved(task,product,module,version,bom,json.dataFingerprint(bom.inputBasis())) : null;
    if(!Set.of("READY","RETURNED","FROZEN","SUBMITTED","APPROVED").contains(module.getModuleStatus())
        ||!"TECH_BOM_VERIFIED".equals(module.getLastValidationCode())||!bom.ready())
      throw new IllegalStateException("完整BOM尚未校验保存，请先处理BOM补录");
    if(bom.nodes().stream().anyMatch(node->node.resolvedMaterialCode()==null||node.categoryCode()==null||node.purchasingUnit()==null
        ||node.quantityPerParent()==null||node.quantityPerParent().signum()<0||node.quantityPerTop()==null||node.quantityPerTop().signum()<0))
      throw new IllegalStateException("完整BOM物料、分类或用量依据不完整");
    return new Saved(task,product,module,version,bom,json.dataFingerprint(bom.inputBasis()));
  }
}
