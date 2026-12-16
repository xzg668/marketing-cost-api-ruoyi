package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewRequest;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse.Identity;
import com.sanhua.marketingcost.entity.QuoteTechModule;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** Resolves identity and original module permissions without creating a task or reading draft contents. */
@Component
public class TechnicalDataPreviewContext {
  private final TechnicalDataReadPolicy packageAccess;
  public record Context(TechnicalBomContextQuery.Target target, Identity identity,
      Set<TechnicalDataModuleType> editable, List<ModuleRevision> modules) {}
  public record ModuleRevision(String type, Integer revision, Long versionId, String status) {}
  private final TechnicalBomContextQuery contexts;
  private final QuoteTechnicalDataRepository products;
  private final TechnicalDataTaskRepository tasks;

  public TechnicalDataPreviewContext(TechnicalBomContextQuery contexts, QuoteTechnicalDataRepository products,
      TechnicalDataTaskRepository tasks, TechnicalDataReadPolicy packageAccess) {
    this.packageAccess = packageAccess;
    this.contexts=contexts; this.products=products; this.tasks=tasks;
  }

  public Context read(Long itemId, TechnicalDataPreviewRequest request, TechnicalDataActor actor) {
    if (request == null || itemId == null || itemId <= 0) throw invalid("报价产品行和检查内容不能为空");
    try { java.time.YearMonth.parse(request.accountingMonth()); }
    catch (RuntimeException error) { throw invalid("核算月份应为 YYYY-MM"); }
    if (actor == null || actor.userId() == null || !actor.canReadTasks()) throw forbidden();
    var product = products.findActiveProduct(itemId, request.accountingMonth()).orElse(null);
    TechnicalBomContextQuery.Target target;
    Set<TechnicalDataModuleType> editable;
    List<QuoteTechModule> modules = List.of();
    if (product == null) {
      target = contexts.readPreview(itemId, request.accountingMonth(), actor);
      // Existing admin BOM preview is the only pre-task temporary editing permission.
      editable = actor.admin() && !actor.oaSession() ? Set.of(TechnicalDataModuleType.DRAWING_BOM) : Set.of();
    } else {
      var task = products.findTask(product.getTaskId()).orElseThrow(TechnicalDataPreviewContext::forbidden);
      modules = tasks.findModules(product.getId());
      if (!actor.canReadTask(task, modules)) throw forbidden();
      target = contexts.read(task, product);
      editable = modules.stream().filter(module -> actor.canPreviewModule(task, module)
          || packageAccess.canAdjustPackage(actor, module))
          .map(module -> TechnicalDataModuleType.valueOf(module.getModuleType())).collect(Collectors.toUnmodifiableSet());
    }
    var context = target.context();
    var unit = BusinessUnitContext.getCurrentBusinessUnitType();
    if (unit != null && !Objects.equals(unit, context.businessUnitType())
        || request.businessUnitType() != null && !Objects.equals(request.businessUnitType(), context.businessUnitType())
        || request.priceOrgCode() != null && !Objects.equals(request.priceOrgCode(), context.priceOrgCode())) throw forbidden();
    Long productId = product == null ? null : product.getId();
    Integer version = product == null ? null : product.getRowVersion();
    if (request.productId() != null && !Objects.equals(request.productId(), productId)) throw forbidden();
    if (request.expectedProductVersion() != null && !Objects.equals(request.expectedProductVersion(), version))
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT,"当前产品版本已变化，请刷新后检查");
    if (request.inputs() != null && !request.inputs().supplied().isEmpty()) {
      if (!editable.containsAll(request.inputs().supplied())) throw forbidden();
      if (product != null && (request.productId() == null || request.expectedProductVersion() == null))
        throw invalid("检查当前输入须提供产品身份和预期版本");
    }
    var identity = new Identity(itemId, context.oaFormId(), context.accountingMonth(), context.businessUnitType(),
        context.priceOrgCode(), context.materialOrganizationCode(), context.productCode(), productId, version, actor.userId());
    return new Context(target, identity, editable, modules.stream().map(module -> new ModuleRevision(
        module.getModuleType(), module.getRowVersion(), module.getCurrentVersionId(), module.getModuleStatus())).toList());
  }
  private static TechnicalDataTaskException invalid(String message) {
    return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.INVALID_REQUEST,message);
  }
  private static TechnicalDataTaskException forbidden() {
    return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.FORBIDDEN,"无权检查此产品、月份、组织或模块输入");
  }
}
