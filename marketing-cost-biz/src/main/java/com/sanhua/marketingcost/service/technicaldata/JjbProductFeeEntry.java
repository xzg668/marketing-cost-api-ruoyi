package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.QuoteTechModule;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.service.reprice.QuotationWrite;
import java.util.List;
import java.util.Objects;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class JjbProductFeeEntry {
  public enum Action { REQUEST, EDIT, DISPATCH, VIEW, EFFECTIVE }

  public record Entry(boolean available, String reason, Long taskId, Long productId, Action action,
                      boolean canRecalculate, boolean adminDirect) {
    static Entry unavailable(String reason) {
      return new Entry(false, reason, null, null, null, false, false);
    }
  }

  private final JjbProductFeeScope scope;
  private final QuoteTechnicalDataRepository records;
  private final TechnicalDataTaskRepository tasks;
  private final TechnicalDataTaskApplicationService application;
  private final TechnicalDataCostingSources sources;
  private final TechnicalDataAdminDirectSave directSave;

  public JjbProductFeeEntry(JjbProductFeeScope scope, QuoteTechnicalDataRepository records,
      TechnicalDataTaskRepository tasks, TechnicalDataTaskApplicationService application,
      TechnicalDataCostingSources sources, TechnicalDataAdminDirectSave directSave) {
    this.scope = scope;
    this.records = records;
    this.tasks = tasks;
    this.application = application;
    this.sources = sources;
    this.directSave = directSave;
  }

  @Transactional(readOnly = true)
  public Entry read(String oaNo, long itemId, String month, long versionId, TechnicalDataActor actor) {
    var target = scope.read(oaNo, itemId, month, versionId, false);
    return entry(target, month, actor);
  }

  @QuotationWrite
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Entry request(String oaNo, long itemId, String month, long versionId, TechnicalDataActor actor) {
    if (!actor.canPublish() || actor.oaSession()) throw new AccessDeniedException("当前账号无权发起费用补录");
    var target = scope.read(oaNo, itemId, month, versionId, true);
    var current = entry(target, month, actor);
    if (!current.available()) throw new IllegalArgumentException(current.reason());
    if (current.action() != Action.REQUEST) return current;
    application.requestProductFees(target.owned(), month, actor);
    return entry(target, month, actor);
  }

  @QuotationWrite
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public TechnicalDataAdminDirectSave.Result submit(String oaNo, long itemId, String month, long versionId,
      TechnicalDataAdminDirectSave.Request request, TechnicalDataActor actor) {
    if (!actor.canPublish() || actor.oaSession()) throw new AccessDeniedException("当前账号无权提交费用补录");
    var current = entry(scope.read(oaNo, itemId, month, versionId, true), month, actor);
    if (current.action() != Action.EFFECTIVE && (current.action() != Action.EDIT || !current.adminDirect())) {
      throw new AccessDeniedException("当前任务不允许直接提交新品费用");
    }
    return directSave.saveProductFees(current.taskId(), current.productId(), request, actor);
  }

  private Entry entry(JjbProductFeeScope.Result target, String month, TechnicalDataActor actor) {
    var owned = target.owned();
    if (!actor.canAccessForm(owned.form().getId())) throw new AccessDeniedException("无权访问该报价");
    if (target.reason() != null) return Entry.unavailable(target.reason());
    boolean canCost = !actor.oaSession() && actor.has("ingest:quote:cost-run:execute");
    var product = records.findActiveProduct(owned.item().getId(), month).orElse(null);
    if (product == null) {
      if (!actor.canPublish()) return Entry.unavailable("当前产品尚未分派费用补录");
      var fact = sources.previewFeeProfile(owned.item().getId(), month);
      return publicProfile(fact.availability(), fact.reasonCode())
          ? new Entry(true, null, null, null, Action.REQUEST, canCost, false)
          : Entry.unavailable("请在原技术补录流程核实产品资料来源：" + fact.reason());
    }
    var task = records.findTask(product.getTaskId()).orElseThrow(() -> new IllegalStateException("产品补录任务不存在"));
    if (!Objects.equals(task.getOaFormId(), owned.form().getId())
        || !Objects.equals(task.getBusinessUnitType(), owned.businessUnit())
        || !Objects.equals(task.getOaFormItemId(), owned.item().getId())
        || !Objects.equals(task.getAccountingMonth(), month)) throw new IllegalStateException("费用补录任务与报价范围不一致");
    var modules = tasks.findModules(product.getId());
    if (!actor.canReadTask(task, modules)) return Entry.unavailable("当前产品未分派给本人");
    var profile = modules.stream().filter(m -> "PROFILE".equals(m.getModuleType())).findFirst().orElse(null);
    if (profile == null || !Integer.valueOf(2).equals(product.getContentSchemaVersion())) {
      return Entry.unavailable("本产品历史补录资料只读");
    }
    boolean requested = TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES.equals(profile.getRequirementReasonCode());
    if (!requested) {
      String reason = appendRestriction(task, profile);
      if (reason != null) return view(task.getId(), product.getId(), reason);
      var fact = sources.previewFeeProfile(owned.item().getId(), month);
      if (!publicProfile(fact.availability(), fact.reasonCode())) {
        return view(task.getId(), product.getId(), "请在原技术任务办理普通产品资料：" + fact.reason());
      }
      if (!actor.canCoordinateTask(task)) return view(task.getId(), product.getId(), "请由报价办理人申请本产品费用补录");
      return new Entry(true, null, task.getId(), product.getId(), Action.REQUEST, canCost, false);
    }
    var fact = sources.previewFeeProfile(owned.item().getId(), month);
    // 创建后的返回仍处于写事务；只读预览可能只看到创建前的 U9/裸品公共来源。
    if (!TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES.equals(fact.reasonCode())
        && !publicProfile(fact.availability(), fact.reasonCode())) {
      return view(task.getId(), product.getId(), "本产品资料来源已变化，请先在原技术任务核实：" + fact.reason());
    }
    boolean effective = product.getEffectiveVersionId() != null && profile.getCurrentVersionId() != null
        && TechnicalDataSubmissionState.submitted(product.getProductStatus())
        && TechnicalDataSubmissionState.retainsSubmittedMaterials(task.getTaskStatus())
        && TechnicalDataSubmissionState.submitted(profile.getModuleStatus());
    boolean quoteDirect = actor.canSubmitUnassignedProductFees(task, modules);
    Action action;
    if (effective) action = Action.EFFECTIVE;
    else if (quoteDirect || actor.canEditModule(task, profile)
        && (actor.admin() || !actor.canFillUnassignedProductFee(task, profile))) action = Action.EDIT;
    else if (actor.canCoordinateTask(task) && awaitingAssignment(profile)) {
      String restriction = appendRestriction(task, profile);
      if (restriction != null) return view(task.getId(), product.getId(), restriction);
      if (modules.stream().anyMatch(m -> m.getAssigneeUserId() != null
          && !TechnicalDataSubmissionState.submitted(m.getModuleStatus()))) {
        return view(task.getId(), product.getId(), "请待原办理人完成本轮资料后，再在原技术任务追加分派");
      }
      action = Action.DISPATCH;
    } else return view(task.getId(), product.getId(), "请在原技术任务查看办理进度，待本产品资料提交生效后再核算");
    return new Entry(true, null, task.getId(), product.getId(), action, canCost,
        actor.canFillUnassigned(task) || quoteDirect);
  }

  private static Entry view(long taskId, long productId, String reason) {
    return new Entry(true, reason, taskId, productId, Action.VIEW, false, false);
  }

  static boolean publicProfile(TechnicalDataAvailability availability, String reason) {
    return availability == TechnicalDataAvailability.AVAILABLE
        && ("U9_ORIGINAL_AVAILABLE".equals(reason) || TechnicalDataProductMaterialCheck.PROPERTY_AVAILABLE.equals(reason) || "BARE_BODY_MATERIALS".equals(reason));
  }

  static String appendRestriction(QuoteTechTask task, QuoteTechModule profile) {
    if (profile.getCurrentVersionId() != null || profile.getAssigneeUserId() != null
        || !List.of("NOT_REQUIRED", "PENDING").contains(Objects.toString(profile.getModuleStatus(), ""))) {
      return "普通产品资料已有办理或冻结记录，请在原技术任务查看；需修改时按原流程退回办理";
    }
    if ("UNASSIGNED".equals(task.getTaskStatus()) && task.getAssigneeUserId() == null) return null;
    if ("PUBLISHED".equals(task.getExternalTaskStatus()) && task.getOaAssignmentVersion() != null
        && task.getOaAssignmentVersion() > 0
        && List.of("PENDING", "SUBMITTED", "APPROVED").contains(Objects.toString(task.getTaskStatus(), ""))) return null;
    return "原技术任务当前不能追加分派；请在原任务核实已提交资料或等待 OA 办理结果";
  }

  private static boolean awaitingAssignment(QuoteTechModule profile) {
    return Integer.valueOf(1).equals(profile.getRequiredFlag()) && profile.getAssigneeUserId() == null
        && profile.getCurrentVersionId() == null && "PENDING".equals(profile.getModuleStatus());
  }
}
