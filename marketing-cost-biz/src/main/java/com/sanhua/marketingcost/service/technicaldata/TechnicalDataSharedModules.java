package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaWorkflowRepository;
import com.sanhua.marketingcost.mapper.QuoteTechTaskMapper;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataSharedModuleRepository.Owner;
import java.time.YearMonth;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 分派、草稿与送审属于当前报价产品。只有已确认且适用的资料才能跨报价采用。 */
@Service
public class TechnicalDataSharedModules {
  public static final String REQUESTED_PRODUCT_FEES = "JJB_PRODUCT_FEES_REQUESTED";
  private final TechnicalDataSharedModuleRepository repository;

  private final QuoteTechTaskMapper tasks;
  private final TechnicalDataOaWorkflowRepository workflow;
  private final OaMessageCodec codec;

  public TechnicalDataSharedModules(TechnicalDataSharedModuleRepository repository, QuoteTechTaskMapper tasks,
      TechnicalDataOaWorkflowRepository workflow, OaMessageCodec codec) {
    this.repository = repository;
    this.tasks = tasks;
    this.workflow = workflow;
    this.codec = codec;
  }

  public record Scope(String material, long itemId, String businessUnit, String organization, String month) {
    public Scope {
      material = material == null ? "" : material.trim();
      Objects.requireNonNull(businessUnit);
      Objects.requireNonNull(organization);
      YearMonth.parse(month);
    }

    static Scope of(QuoteBomReadContext context) {
      String code = context.productCode();
      // 核算为无料号产品生成的临时键不能用于跨报价复用。
      if (code != null && (code.startsWith("MODEL:") || code.startsWith("DRAWING:") || code.startsWith("SPEC:"))) code = null;
      return new Scope(code, context.oaFormItemId(), context.businessUnitType(),
          context.priceOrgCode(), context.accountingMonth());
    }

    static Scope of(TechnicalDataProductSource product, String month) {
      return new Scope(product.materialNo(), product.oaFormItemId(), product.businessUnitType(),
          product.applicableOrgCode(), month);
    }

    static Scope of(Owner owner) {
      return new Scope(owner.materialNo(), owner.quoteItemId(), owner.businessUnit(),
          owner.organization(), owner.accountingMonth());
    }

    boolean current(Owner owner) {
      return itemId == owner.quoteItemId() && month.equals(owner.accountingMonth());
    }

    boolean applicable(Owner owner) {
      return businessUnit.equals(owner.businessUnit()) && organization.equals(owner.organization())
          && (!Set.of("SALARY", "NET_LOSS").contains(owner.moduleType())
              || YearMonth.parse(month).getYear() == YearMonth.parse(owner.accountingMonth()).getYear());
    }
  }

  public static String identity(String materialNo, long quoteItemId) {
    // OA 仅给型号时不能据此认定两张报价是同一产品；保留稳定来源行身份。
    return materialNo == null || materialNo.isBlank() ? "QUOTE_LINE:" + quoteItemId : "MATERIAL:" + materialNo.trim();
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void requireOwnership(long productId, String type) {
    checkLocalModule(productId, type);
  }

  void checkLocalModule(long productId, String type) {
    if ("PRICE".equals(type)) throw new IllegalArgumentException("价格必须按缺价料号占用，不能按成品模块占用");
    var current = repository.module(productId, type);
    if (current == null) throw conflict("产品缺少补录模块：" + type);
    if ("PROFILE".equals(type)) {
      var requested = requestedFees(current.quoteItemId(), current.accountingMonth());
      if (requested != null && requested.moduleId() == current.moduleId()) return;
    }
    // 任务、产品和版本锁由保存/分派事务持有。另一报价的草稿不参与本行唯一性检查。
    for (var other : repository.working(Scope.of(current), type)) {
      if (other.moduleId() != current.moduleId()) throw conflict("本报价产品的" + label(type) + "有重复办理记录，请核实");
    }
  }

  public boolean isRequestedFeeProduct(com.sanhua.marketingcost.entity.QuoteTechProduct product) {
    if (product.getOaFormItemId() == null || product.getId() == null) return false;
    var owner = requestedFees(product.getOaFormItemId(), product.getAccountingMonth());
    return owner != null && owner.productId() == product.getId();
  }

  public static boolean isRequestedFeeModule(com.sanhua.marketingcost.entity.QuoteTechModule module) {
    return module != null && "PROFILE".equals(module.getModuleType())
        && REQUESTED_PRODUCT_FEES.equals(module.getRequirementReasonCode());
  }

  public TechnicalDataSharedModuleRepository.Owner requestedFees(long itemId, String month) {
    return repository.requestedFees(itemId, month);
  }

  public TechnicalDataSharedModuleRepository.Owner effectiveRequestedFees(long itemId, String month) {
    return repository.effectiveRequestedFees(itemId, month);
  }

  @Transactional(readOnly = true)
  public Owner find(Scope scope, String type) {
    return com.sanhua.marketingcost.service.pricing.QuotationPreviewReads.read(this,
        List.of(scope, type), () -> {
          var accepted = accepted(scope, type);
          if (accepted != null) return accepted;
          var local = repository.working(scope, type);
          if (local.size() > 1) throw conflict("本报价产品的" + label(type) + "有重复办理记录，请核实");
          return local.isEmpty() ? null : local.getFirst();
        });
  }

  private Owner accepted(Scope scope, String type) {
    if (scope.material().isEmpty()) return null;
    for (var owner : repository.submitted(scope, type)) {
      if (scope.applicable(owner) && confirmed(owner)) return owner;
    }
    return null;
  }

  boolean confirmed(Owner owner) {
    var task = tasks.selectById(owner.taskId());
    if (TechnicalDataAdminDirectSave.isPublished(task)) return true;
    if (task == null || task.getOaFlowId() == null) return false;
    var flow = workflow.findFlow(task.getOaFlowId());
    return flow != null && Objects.equals(task.getOaFormId(), flow.oaFormId()) && flow.financeReady()
        && flow.confirmedFingerprint() != null
        && flow.confirmedFingerprint().equals(codec.canonicalHash(workflow.submissionBasis(flow.id())));
  }

  static String label(String type) {
    return switch (type) {
      case "PROFILE" -> "产品资料"; case "DRAWING_BOM" -> "电子图库";
      case "MANUFACTURING" -> "制造件资料"; case "PACKAGE" -> "包装";
      case "AUXILIARY" -> "辅料"; case "SOLDER" -> "焊料";
      case "SALARY" -> "工资"; case "NET_LOSS" -> "净损失率";
      default -> throw new IllegalArgumentException("不支持的共享产品模块：" + type);
    };
  }

  private TechnicalDataTaskException conflict(String message) {
    return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.SHARED_MODULE_CONFLICT, message);
  }
}
