package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewRequest;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy;
import com.sanhua.marketingcost.mapper.QuoteTechModuleMapper;
import com.sanhua.marketingcost.service.QuoteMonthCloseLocks;
import com.sanhua.marketingcost.service.QuotePricingPeriod;
import com.sanhua.marketingcost.service.costing.CmsProductLookup;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 经办人一次选择工资、辅料共同使用的成品。重新读取候选和权限，绝不改 OA 或 U9 BOM。 */
@Service
public class TechnicalCmsProductSelection {
  private static final Set<TechnicalDataModuleType> FEES =
      Set.of(TechnicalDataModuleType.SALARY, TechnicalDataModuleType.AUXILIARY);
  private final TechnicalDataPreviewContext contexts;
  private final TechnicalDataProductMaterialCheck sources;
  private final QuoteTechnicalDataRepository repository;
  private final TechnicalDataPublicSourceCheck checks;
  private final QuoteTechModuleMapper modules;
  private final TechnicalDataGalleryReturnMaterials gaps;
  private final JdbcTemplate jdbc;
  private final OaMessageCodec codec;
  private final QuotePricingPeriod periods;
  private final QuoteMonthCloseLocks locks;
  private final OaWorkflowAccessPolicy workflow;

  public TechnicalCmsProductSelection(TechnicalDataPreviewContext contexts, TechnicalDataProductMaterialCheck sources,
      QuoteTechnicalDataRepository repository, TechnicalDataPublicSourceCheck checks, QuoteTechModuleMapper modules,
      TechnicalDataGalleryReturnMaterials gaps, JdbcTemplate jdbc, OaMessageCodec codec, QuotePricingPeriod periods,
      QuoteMonthCloseLocks locks, OaWorkflowAccessPolicy workflow) {
    this.contexts=contexts; this.sources=sources; this.repository=repository; this.checks=checks; this.modules=modules;
    this.gaps=gaps; this.jdbc=jdbc; this.codec=codec; this.periods=periods; this.locks=locks; this.workflow=workflow;
  }

  public record Response(CmsProductLookup.Match match, String revision, boolean editable, Long productId) {}
  public record Request(String accountingMonth, String revision, String materialCode) {}

  @Transactional(readOnly=true)
  public Response read(Long itemId, String month, TechnicalDataActor actor) {
    var scope = context(itemId,month,actor);
    return options(scope,actor);
  }

  private TechnicalDataPreviewContext.Context context(Long itemId, String month, TechnicalDataActor actor) {
    return contexts.read(itemId,new TechnicalDataPreviewRequest(month,null,null,null,null,null,null),actor);
  }

  private Response options(TechnicalDataPreviewContext.Context scope, TechnicalDataActor actor) {
    var context = scope.target().context();
    var match = sources.cmsProduct(context);
    var product = scope.identity().productId();
    boolean canEdit = actor.canViewSupplementOverview();
    if (product != null) {
      var owner = repository.findProduct(product).orElseThrow();
      var task = repository.findTask(owner.getTaskId()).orElseThrow();
      canEdit = !TechnicalDataSubmissionState.retainsSubmittedMaterials(task.getTaskStatus())
          && ("UNASSIGNED".equals(task.getTaskStatus()) && actor.canCoordinateTask(task)
              || modules.selectByTaskId(task.getId()).stream().anyMatch(module ->
                  Set.of("DRAWING_BOM","AUXILIARY","SALARY").contains(module.getModuleType())
                      && actor.canEditModule(task, module)));
    }
    String revision = codec.canonicalHash(Arrays.asList(context.oaFormItemId(),context.accountingMonth(),
        product,scope.identity().productVersion(),match));
    return new Response(match, revision, canEdit && match.candidates().size()>1, product);
  }

  @Transactional(isolation=Isolation.READ_COMMITTED)
  public Response select(Long itemId, Request request, TechnicalDataActor actor) {
    if (request == null || request.materialCode() == null || request.materialCode().isBlank() || request.revision() == null)
      throw new IllegalArgumentException("请选择成品料号");
    // 锁定前检查报价行归属。等待其他经办人完成后还会重读权限、当前任务与版本。
    context(itemId, request.accountingMonth(), actor);
    // 两个同时打开的页面按报价行串行，再核对所见的候选、版本和上次选择。
    jdbc.queryForList("SELECT id FROM oa_form_item WHERE id=? FOR UPDATE",Long.class,itemId);
    var scope = context(itemId,request.accountingMonth(),actor);
    var context = scope.target().context();
    var productId = scope.identity().productId();
    workflow.requireItemOpen(context.oaFormId(), itemId);
    if (productId == null) {
      workflow.requireCosting(context.oaFormId());
      periods.requireActiveMonth(context.accountingMonth(),context.businessUnitType());
    } else {
      var product=repository.findProduct(productId).orElseThrow();
      repository.lockTask(product.getTaskId()).orElseThrow();
      var current=repository.lockProduct(productId).orElseThrow();
      if (!Objects.equals(current.getRowVersion(),product.getRowVersion())
          || !Integer.valueOf(1).equals(current.getActiveFlag())) throw changed();
      repository.lockModules(productId);
    }
    locks.requireOpen(context.businessUnitType(),context.accountingMonth(),itemId);
    var current = options(scope,actor);
    if (!current.editable())
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.FORBIDDEN,"当前不能更改工资和辅料使用的料号");
    if (!Objects.equals(current.revision(),request.revision())) throw changed();
    if (current.match().candidates().stream().noneMatch(row -> row.materialCode().equals(request.materialCode())))
      throw new IllegalArgumentException("所选料号已不适用于当前型号，请刷新后重选");
    if (Objects.equals(request.materialCode(),current.match().selected())) return current;
    jdbc.update("""
        INSERT INTO lp_quote_model_cms_choice(oa_form_item_id,period_month,material_org,quote_model,material_code,selected_by)
        VALUES(?,?,?,?,?,?)
        ON DUPLICATE KEY UPDATE material_code=VALUES(material_code),selected_by=VALUES(selected_by),selected_at=NOW(3)
        """,itemId,context.accountingMonth(),context.materialOrganizationCode(),current.match().model(),request.materialCode(),actor.userId());
    if (productId != null) refresh(context,productId,actor);
    return options(scope,actor);
  }

  private void refresh(QuoteBomReadContext context, Long productId, TechnicalDataActor actor) {
    var product=repository.lockProduct(productId).orElseThrow();
    var rows=repository.lockModules(productId);
    var facts = checks.previewInCurrentTransaction(context, FEES);
    for (var fact : facts) {
      var module=rows.stream().filter(row -> fact.moduleType().name().equals(row.getModuleType())).findFirst().orElseThrow();
      if (module.getAssigneeUserId()!=null || module.getCurrentVersionId()!=null
          || !Set.of("NOT_REQUIRED","PENDING").contains(module.getModuleStatus())) continue;
      var requirement=new TechnicalDataModuleRequirement(module.getModuleType(),fact.availability()==TechnicalDataAvailability.MISSING,
          fact.reasonCode(),fact.reason(),fact.availability(),fact.sourceReference(),fact.checkedAt());
      String status=fact.availability()==TechnicalDataAvailability.AVAILABLE?"NOT_REQUIRED":"PENDING";
      if (modules.refreshRequirement(module.getId(),module.getRowVersion(),requirement,status)!=1) throw changed();
    }
    if (actor.canEdit()) gaps.reconcileOpenDraft(product.getTaskId(), actor, facts);
  }

  private static TechnicalDataTaskException changed() {
    return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT,
        "成品候选或已选料号发生变化，请刷新后重选");
  }
}
