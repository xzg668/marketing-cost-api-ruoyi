package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceRequirementsResponse;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository;
import com.sanhua.marketingcost.mapper.QuoteTechModuleMapper;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.time.LocalDateTime;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 检查本人当前BOM的价格需求，只更新原技术模块，不生成正式核算BOM或采用月价。 */
@Service
public class TechnicalDataBomPriceCheck {
  private final TechnicalDataReadPolicy packageAccess;
  private static final Logger log = LoggerFactory.getLogger(TechnicalDataBomPriceCheck.class);
  private static final Set<String> INPUTS = Set.of("MANUFACTURING", "PACKAGE", "SOLDER", "PRICE");
  private final QuoteTechnicalDataRepository repository;
  private final QuoteTechModuleMapper modules;
  private final TechnicalDataGalleryReturnMaterials materialGaps;
  private final TechnicalDataPriceEditor editor;
  private final TechnicalDataPriceRequirements requirements;
  private final TechnicalDataPriceApplicationService prices;
  private final TechnicalDataVersionContentCodec content;
  private final TechnicalDataOaRecipientRepository recipients;
  private final com.fasterxml.jackson.databind.ObjectMapper json;
  private final TransactionTemplate transaction;

  public record Result(boolean checked, int missing, int shared, List<String> issues) {}

  public TechnicalDataBomPriceCheck(QuoteTechnicalDataRepository repository, QuoteTechModuleMapper modules,
      TechnicalDataPriceEditor editor, TechnicalDataPriceRequirements requirements,
      TechnicalDataPriceApplicationService prices, TechnicalDataVersionContentCodec content,
      TechnicalDataOaRecipientRepository recipients, PlatformTransactionManager manager, com.fasterxml.jackson.databind.ObjectMapper json,
      TechnicalDataGalleryReturnMaterials materialGaps, TechnicalDataReadPolicy packageAccess) {
    this.packageAccess = packageAccess;
    this.materialGaps = materialGaps;
    this.json = json;
    this.repository = repository; this.modules = modules; this.editor = editor; this.requirements = requirements;
    this.prices = prices; this.content = content; this.recipients = recipients;
    this.transaction = new TransactionTemplate(manager);
  }

  public void afterSaved(Long productId, TechnicalDataActor actor) {
    refresh(productId,actor,false);
  }

  public void afterAuxiliarySaved(Long productId, TechnicalDataActor actor) {
    refresh(productId,actor,true);
  }

  private void refresh(Long productId, TechnicalDataActor actor, boolean completeBomOnly) {
    try {
      var ready = transaction.execute(status -> {
        if (completeBomOnly && !TechnicalBomPriceReadiness.active(modules.selectByProductId(productId))) return false;
        var scope = scope(productId, actor);
        var current = repository.lockModules(productId);
        if (completeBomOnly && !TechnicalBomPriceReadiness.active(current)) return false;
        if (TechnicalBomPriceReadiness.active(current)) {
          if (!scope.financialAdjustment()) materialGaps.reconcileOpenDraft(scope.task().getId(), actor);
          return true;
        }
        if (returnedPriceNeedsCheck(current, scope.price(), actor.canEditModule(scope.task(), scope.price()))) return true;
        return current.stream().filter(row -> "MANUFACTURING".equals(row.getModuleType()))
            .allMatch(row -> !Integer.valueOf(1).equals(row.getRequiredFlag()) || "READY".equals(row.getModuleStatus()));
      });
      if (Boolean.TRUE.equals(ready)) check(productId, actor);
    } catch (RuntimeException exception) {
      // 保存已提交，检查/审批并发不能误报为保存失败。
      log.warn("saved technical materials; price check requires retry: product={}", productId, exception);
    }
  }

  /** 每次保存用料都按本次内容取价。第一次查过或之前无需补价，不能代替这次检查。 */
  static boolean returnedPriceNeedsCheck(List<QuoteTechModule> modules, QuoteTechModule price, boolean editable) {
    if (Integer.valueOf(1).equals(price.getRequiredFlag()) && !editable) return false;
    if (!Set.of("NOT_REQUIRED", "PENDING", "EDITING", "READY", "RETURNED").contains(price.getModuleStatus())) return false;
    boolean changed = false;
    for (var input : modules) {
      if (TechnicalVacuumPower.onlyPower(input.getRequirementReasonCode())) continue;
      if (!Integer.valueOf(1).equals(input.getRequiredFlag())
          || !Set.of("DRAWING_BOM", "MANUFACTURING", "PACKAGE", "SOLDER").contains(input.getModuleType())) continue;
      if (input.getCurrentVersionId() == null
          || !Set.of("READY", "RETURNED", "FROZEN", "SUBMITTED", "APPROVED").contains(input.getModuleStatus())) return false;
      if ("READY".equals(input.getModuleStatus())) changed = true;
    }
    return changed;
  }

  public Result check(Long productId, TechnicalDataActor actor) {
    // 先验证权限；异常处理不能把越权访问变为状态写入。
    transaction.executeWithoutResult(status -> scope(productId, actor));
    try {
      return transaction.execute(status -> {
        var scope = scope(productId, actor);
        var current = repository.lockModules(productId);
        if (!scope.financialAdjustment() && "PUBLISHED".equals(scope.task().getExternalTaskStatus())
            && !materialGaps.retireReplacedInputs(scope.task(), current, actor).isEmpty()) {
          current = repository.lockModules(productId);
        }
        String waiting = TechnicalBomPriceReadiness.waiting(current);
        // 图库允许逐件保存。没有已分派的价格需求时，先等制造件补齐，避免把暂缺的分支写成价格查询失败。
        boolean partialDrawing = waiting == null && !TechnicalBomPriceReadiness.active(current)
            && !Integer.valueOf(1).equals(scope.price().getRequiredFlag())
            && current.stream().anyMatch(row -> "MANUFACTURING".equals(row.getModuleType())
                && "MANUFACTURING_RAW_MISSING".equals(row.getRequirementReasonCode())
                && Integer.valueOf(1).equals(row.getRequiredFlag()) && "EDITING".equals(row.getModuleStatus()));
        if (partialDrawing) waiting = "请在「BOM补录」补齐待补用料并保存，系统会自动检查价格";
        if (waiting != null) {
          var price = scope.price();
          var pending = new TechnicalDataModuleRequirement("PRICE",false,
              partialDrawing ? "PRICE_BOM_NOT_READY" : TechnicalBomPriceReadiness.WAITING,
              waiting,TechnicalDataAvailability.UNCONFIRMED,null,LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE));
          if (modules.refreshRequirement(price.getId(),price.getRowVersion(),pending,"PENDING") != 1)
            throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT, "价格资料已变化，请刷新后重试");
          return new Result(false, 0, 0, List.of(waiting));
        }
        // 财务只改包装。按已保存的价格需求和包装行重新核对，不打开其他办理人的私有编辑页。
        var checked = scope.financialAdjustment()
            ? requirements.check(scope.task(), scope.product())
            : editor.currentRequirements(scope.task(), scope.product(), actor);
        var result = update(scope, checked, actor);
        // 已由同单其他产品填写的价格只保存引用，技术员无需再填一次。
        if (!scope.financialAdjustment()) prices.prepareSharedReference(scope.task().getId(), actor);
        return result;
      });
    } catch (TechnicalDataTaskException exception) {
      throw exception;
    } catch (RuntimeException exception) {
      log.warn("technical BOM price check failed: product={}", productId, exception);
      String message = exception instanceof com.sanhua.marketingcost.service.ingest.QuoteIngestException
          || exception instanceof com.sanhua.marketingcost.service.effectivebom.QuoteEffectiveBomQueryException
          || exception instanceof com.sanhua.marketingcost.service.EffectiveTechnicalDataException
          || exception instanceof IllegalArgumentException
          ? exception.getMessage() : "计价物料检查失败，请重试；已填资料保留";
      return transaction.execute(status -> {
        var scope = scope(productId, actor);
        var checked = requirements.checkAfterBomFailure(scope.task(), scope.product(), message);
        return update(scope, checked, actor);
      });
    }
  }

  private Scope scope(Long id, TechnicalDataActor actor) {
    var found = repository.findProduct(id).orElseThrow(() -> invalid("补录产品不存在"));
    var task = repository.lockTask(found.getTaskId()).orElseThrow();
    var product = repository.lockProduct(id).orElseThrow();
    var all = repository.lockModules(id);
    var price = all.stream().filter(row -> "PRICE".equals(row.getModuleType())).findFirst().orElseThrow();
    var adjustment = all.stream().filter(row -> packageAccess.canAdjustPackage(actor, row)).findFirst().orElse(null);
    if (actor == null || !Integer.valueOf(1).equals(product.getActiveFlag())
        || adjustment == null && all.stream().noneMatch(row -> (INPUTS.contains(row.getModuleType())
            || ("DRAWING_BOM".equals(row.getModuleType()) || "AUXILIARY".equals(row.getModuleType())) && TechnicalBomPriceReadiness.active(all))
            && actor.canEditModule(task, row)))
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.FORBIDDEN, "只能检查本人正在补录的产品");
    if (!Set.of("PENDING", "NOT_REQUIRED", "EDITING", "READY", "RETURNED").contains(price.getModuleStatus()))
      throw invalid("价格资料已提交，不能改变本次审批范围");
    return new Scope(task, product, price, adjustment);
  }

  private Result update(Scope scope, TechnicalDataPriceRequirementsResponse checked, TechnicalDataActor actor) {
    var price = scope.price();
    int sharedCount = (int) checked.items().stream().filter(row -> "SHARED".equals(row.status())).count();
    boolean shared = sharedCount > 0;
    boolean assigned = checked.items().stream().anyMatch(row -> "ASSIGNED".equals(row.status()));
    var entries = checked.items().stream().filter(row -> row.requiresEntry()).toList();
    var draft = priceDraft(price);
    var filled = new HashSet<String>();
    if (draft != null && draft.items() != null) {
      for (var item : draft.items()) {
        if (TechnicalDataPriceRules.validate(item).isEmpty()
            && ("FIXED".equals(item.entryMode()) || entries.stream().noneMatch(row ->
                row.fixedOnly() && row.itemKey().equals(item.itemKey())))) filled.add(item.itemKey());
      }
    }
    int missing = (int) entries.stream().filter(row -> !filled.contains(row.itemKey())).count();
    boolean failed = !checked.issues().isEmpty();
    boolean required = !entries.isEmpty() || shared || assigned;
    boolean otherOwner = price.getAssigneeUserId() != null && !Objects.equals(price.getAssigneeUserId(), actor.userId());
    // 已有价格负责人继续办理；不会被保存制造件的其他人员抢走。
    Long user = otherOwner ? price.getAssigneeUserId() : actor.admin() ? scope.task().getAssigneeUserId() : actor.userId();
    String name = otherOwner ? price.getAssigneeName() : actor.admin() ? scope.task().getAssigneeName() : actor.name();
    if (!otherOwner && scope.financialAdjustment()) {
      user = scope.adjustment().getAssigneeUserId();
      name = scope.adjustment().getAssigneeName();
    }
    if (actor.admin() && user == null && !actor.canFillUnassigned(scope.task()))
      throw invalid("价格缺口尚无明确办理人，请先分派价格板块");
    // 财务补齐或清空包装价后，同步原办理人尚未提交的补价待办，避免保留已消失的缺价。
    if ((!otherOwner || scope.financialAdjustment()) && scope.task().getOaAssignmentVersion() != null
        && scope.task().getOaAssignmentVersion() > 0)
      recipients.manufacturingPriceScope(scope.task().getId(), user, required);
    // 仅在本次补充提交时记录管理员，检查价格不应占用未分派的空板块。
    if (!otherOwner && actor.canCompleteAdminSupplement(scope.task())) {
      user = null;
      name = null;
    }
    String availability = required ? "MISSING" : failed ? "ERROR" : "AVAILABLE";
    String reason = failed ? "TECHNICAL_BOM_PRICE_FAILED" : shared && missing == 0 && !assigned
        ? "TECHNICAL_BOM_PRICE_SHARED" : "TECHNICAL_BOM_PRICE_CHECKED";
    String message = failed ? failureSummary(checked.issues()) : missing > 0 ? "实际计价物料中有 " + missing + " 项需补价"
        : assigned ? "缺价已由原任务办理，请在原任务补齐，无需重复填写"
        : !entries.isEmpty() ? "本轮价格资料已填齐，待提交"
        : shared ? "已沿用其他产品填好的价格，无需重复补录" : "实际计价物料已有可用价格，无需补录";
    String status = failed ? "PENDING" : !required ? "NOT_REQUIRED" : !assigned && missing == 0 && draft != null && draft.items() != null ? "READY"
        : price.getCurrentVersionId() == null ? "PENDING" : "EDITING";
    if (modules.refreshBomPrice(price.getId(), price.getRowVersion(), required, status, reason, message,
        availability, demandEvidence(checked), LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE), user, name) != 1)
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT, "价格检查期间资料已变化，请重试");
    return new Result(!failed, missing, sharedCount, checked.issues());
  }

  /** 模块原因列最多 500 字，完整明细保存在本次需求依据中并随检查结果返回。 */
  static String failureSummary(List<String> issues) {
    var distinct = new LinkedHashSet<>(issues);
    String message = String.join("；", distinct);
    if (message.codePointCount(0, message.length()) <= 500) return message;
    String first = distinct.getFirst();
    String summary = "共 " + distinct.size() + " 项待核实，请在「价格」查看明细";
    return first.codePointCount(0, first.length()) + summary.length() < 500 ? first + "。" + summary : summary;
  }

  private String demandEvidence(TechnicalDataPriceRequirementsResponse checked) {
    var demands = checked.items().stream().filter(row -> row.requiresEntry()
        || Set.of("SHARED", "ASSIGNED").contains(row.status())).toList();
    try {
      return json.writeValueAsString(Map.of("kind", "CURRENT_BOM_PRICE_DEMANDS", "items", demands,
          "issues", checked.issues(), "fingerprint", checked.fingerprint()));
    } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
      throw new IllegalStateException("价格检查依据无法保存", exception);
    }
  }

  private com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Prices priceDraft(QuoteTechModule price) {
    if (price.getCurrentVersionId() == null) return null;
    var version = repository.findVersion(price.getCurrentVersionId()).orElseThrow();
    if (!Objects.equals(version.getProductId(), price.getProductId()) || !"DRAFT".equals(version.getVersionStatus())) return null;
    return content.prices(version);
  }

  private record Scope(QuoteTechTask task, QuoteTechProduct product, QuoteTechModule price, QuoteTechModule adjustment) {
    boolean financialAdjustment() { return adjustment != null; }
  }
  private static TechnicalDataTaskException invalid(String text) {
    return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.INVALID_REQUEST, text);
  }
}
