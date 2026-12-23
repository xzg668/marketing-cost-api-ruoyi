package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.*;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.PriceItem;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaWorkflowRepository;
import com.sanhua.marketingcost.mapper.*;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService;
import com.sanhua.marketingcost.service.PricePrepareScenarioContext;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 补录联动公式交接范围及当前缺口。公共／共享取价仍由现有统一取价服务决定。 */
@Service
public class TechnicalPriceCorrectionService {
  public record Scope(
      String oaNo,
      Long itemId,
      String month,
      String businessUnit,
      QuoteTechTask task,
      QuoteTechProduct product,
      QuoteTechDataVersion version,
      List<PriceItem> items) {}

  private final QuoteTechnicalDataRepository technical;
  private final QuoteTechModuleMapper modules;
  private final OaFormMapper forms;
  private final OaFormItemMapper items;
  private final TechnicalDataVersionContentCodec codec;
  private final TechnicalDataPriceOwnership ownership;
  private final TechnicalDataOaWorkflowRepository workflow;
  private final MakePartMaterialPriceResolveService prices;
  private final TechnicalDataSpecificationPrices specificationPrices;
  private final TechnicalDataActorProvider actors;
  private final OaWorkflowAccessPolicy quotationAccess;
  private final TechnicalDataPricePublication publications;
  private final BomCostingRowMapper costingRows;

  public TechnicalPriceCorrectionService(
      QuoteTechnicalDataRepository technical,
      QuoteTechModuleMapper modules,
      OaFormMapper forms,
      OaFormItemMapper items,
      TechnicalDataVersionContentCodec codec,
      TechnicalDataPriceOwnership ownership,
      TechnicalDataOaWorkflowRepository workflow,
      MakePartMaterialPriceResolveService prices,
      TechnicalDataSpecificationPrices specificationPrices,
      TechnicalDataActorProvider actors,
      OaWorkflowAccessPolicy quotationAccess, TechnicalDataPricePublication publications,
      BomCostingRowMapper costingRows) {
    this.costingRows = costingRows;
    this.technical = technical;
    this.modules = modules;
    this.forms = forms;
    this.items = items;
    this.codec = codec;
    this.ownership = ownership;
    this.workflow = workflow;
    this.prices = prices;
    this.specificationPrices = specificationPrices;
    this.actors = actors;
    this.quotationAccess = quotationAccess;
    this.publications = publications;
  }

  @Transactional(readOnly = true)
  public TechnicalPriceCorrection get(String oaNo, Long itemId, String month) {
    Scope scope = scope(oaNo, itemId, month, null, false);
    if (scope == null) return null;
    var pending = new ArrayList<TechnicalPriceCorrection.Item>();
    var now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    var scenario = PricePrepareScenarioContext.oaLocked(itemId, scope.task().getApplicableOrgCode());
    var drawingInputs = drawingInputs(scope);
    Map<String, TechnicalDataPricePublicationStatus> statuses = null;
    for (var row : scope.items()) {
      if(row.materialNo()==null || row.materialNo().isBlank()) {
        var read=specificationPrices.read(scope.task(),scope.product(),List.of(new TechnicalDataSpecificationPrices.Input(row.specification(),row.unit(),java.math.BigDecimal.ONE)));
        if(!read.values().isEmpty()) continue;
        pending.add(new TechnicalPriceCorrection.Item(row.itemKey(),row.specification(),"TECH_PRICE_CORRECTION_REQUIRED",read.problems().values().iterator().next().message()));
        continue;
      }
      var drawing = drawingInputs.stream().filter(input -> input.matches(row.materialNo(), row.unit()))
          .findFirst().orElse(null);
      var price = drawing != null
          ? prices.calculateDrawingUnitPrice(drawing.code(), drawing.unit(), drawing.specification(),
              month, now, oaNo, scope.businessUnit(), scenario,
              MakePartMaterialPriceResolveService.Purpose.valueOf(drawing.purpose().name()))
          : prices.calculateMaterialUnitPrice(
              row.materialNo(),
              month,
              now.toLocalDate(),
              now,
              oaNo,
              scope.businessUnit(),
              scenario,
              MakePartMaterialPriceResolveService.Purpose.MATERIAL);
      if (price == null) throw new IllegalStateException("取价检查未返回结果：" + row.materialNo());
      if ("OK".equals(price.getStatus())
          && price.getUnitPrice() != null
          && price.getUnitPrice().signum() > 0) continue;
      if (statuses == null) {
        statuses = new HashMap<>();
        for (var status : publications.statuses(scope.version())) statuses.put(status.itemKey(), status);
      }
      var publication = statuses.get(row.itemKey());
      String reason = publication != null && Set.of("WAIT_FINANCE", "FAILED", "UNPUBLISHED").contains(publication.status())
          ? publication.message() : price.getRemark();
      pending.add(
          new TechnicalPriceCorrection.Item(
              row.itemKey(),
              row.materialNo(),
              "TECH_PRICE_CORRECTION_REQUIRED",
              Objects.toString(reason, "补录联动公式尚未形成可用价格")));
    }
    var auth = SecurityContextHolder.getContext().getAuthentication();
    boolean canDownload = !pending.isEmpty() && auth != null && auth.isAuthenticated()
        && !(auth instanceof AnonymousAuthenticationToken) && mayHandle(scope, actors.current());
    return new TechnicalPriceCorrection(
        oaNo,
        itemId,
        month,
        scope.businessUnit(),
        scope.version().getId(),
        scope.version().getContentFingerprint(),
        canDownload,
        List.copyOf(pending));
  }

  /** 导出／预检／确认均重新核验；确认按原任务、产品、流程、版本顺序加锁。 */
  public Scope require(
      TechnicalPriceImportContext context,
      String month,
      String businessUnit,
      TechnicalDataActor actor,
      boolean lock) {
    if (context == null || context.technicalVersionId() == null)
      throw new IllegalArgumentException("缺少补录提交版本及报价上下文");
    Scope scope =
        scope(context.oaNo(), context.oaFormItemId(), month, context.technicalVersionId(), lock);
    if (scope == null || !Objects.equals(scope.businessUnit(), businessUnit))
      throw new IllegalArgumentException("补录版本、月份或业务单元与本次报价不一致");
    if (!mayHandle(scope, actor))
      throw new IllegalArgumentException("无权处理本报价的公式修正，请核对业务单元、核算状态及财务办理人");
    return scope;
  }

  private boolean mayHandle(Scope scope, TechnicalDataActor actor) {
    if (actor == null || actor.oaSession() || actor.userId() == null
        || !(actor.admin() || actor.has("ingest:quote:cost-run:execute"))
        || !actor.admin() && !Objects.equals(BusinessUnitContext.getCurrentBusinessUnitType(), scope.businessUnit()))
      return false;
    var task = scope.task();
    if (task.getOaFlowId() != null) {
      var flow = workflow.findFlow(task.getOaFlowId());
      return flow != null && flow.financeReady()
          && (actor.admin() || Objects.equals(actor.userId(), flow.financeUserId()));
    }
    if (!TechnicalDataAdminDirectSave.isPublished(task)
        || !Objects.equals(scope.product().getEffectiveVersionId(), scope.version().getId())) return false;
    try {
      quotationAccess.requireCosting(task.getOaFormId());
      quotationAccess.requireItemOpen(task.getOaFormId(), scope.itemId());
      return true;
    } catch (IllegalArgumentException unavailable) {
      return false;
    }
  }

  private List<TechnicalDataDrawingPriceInputs> drawingInputs(Scope scope) {
    if (scope.items().isEmpty()) return List.of();
    var effectiveId = scope.product().getEffectiveVersionId();
    if (effectiveId == null) return List.of();
    var version = Objects.equals(effectiveId, scope.version().getId())
        ? scope.version() : technical.findVersion(effectiveId).orElseThrow();
    if (!Objects.equals(version.getProductId(), scope.product().getId())
        || !TechnicalDataSubmissionState.submitted(version.getVersionStatus()))
      throw new IllegalArgumentException("图库计价依据与本产品生效版本不一致");
    return TechnicalDataDrawingPriceInputs.fromVersion(codec, version);
  }

  private Scope scope(String oaNo, Long itemId, String month, Long versionId, boolean lock) {
    try {
      YearMonth.parse(month);
    } catch (RuntimeException error) {
      throw new IllegalArgumentException("核算月份必须为 yyyy-MM");
    }
    var item = items.selectById(itemId);
    var form = item == null ? null : forms.selectById(item.getOaFormId());
    if (form == null || !Objects.equals(form.getOaNo(), oaNo))
      throw new IllegalArgumentException("报价产品行不属于本报价单");
    String businessUnit =
        item.getBusinessUnitType() == null
            ? form.getBusinessUnitType()
            : item.getBusinessUnitType();
    var product = technical.findActiveProduct(itemId, month).orElse(null);
    if (product == null) return null;
    var task =
        (lock ? technical.lockTask(product.getTaskId()) : technical.findTask(product.getTaskId()))
            .orElseThrow();
    if (lock) {
      product = technical.lockProduct(product.getId()).orElseThrow();
      if (task.getOaFlowId() != null) workflow.lockFlow(task.getOaFlowId());
    }
    var priceModules =
        modules.selectByProductId(product.getId()).stream()
            .filter(
                m ->
                    "PRICE".equals(m.getModuleType())
                        && Integer.valueOf(1).equals(m.getRequiredFlag()))
            .toList();
    if (priceModules.isEmpty()) return null;
    var module = priceModules.getFirst();
    if (!Integer.valueOf(1).equals(task.getActiveFlag())
        || !TechnicalDataSubmissionState.submitted(task.getTaskStatus())
        || !TechnicalDataSubmissionState.submitted(product.getProductStatus())
        || !TechnicalDataSubmissionState.submitted(module.getModuleStatus())
        || module.getCurrentVersionId() == null) return null;
    if (versionId != null && !versionId.equals(module.getCurrentVersionId()))
      throw new IllegalArgumentException("提交版本已变化，请回原核算页重新下载");
    var version =
        (lock
                ? technical.lockVersion(module.getCurrentVersionId())
                : technical.findVersion(module.getCurrentVersionId()))
            .orElseThrow();
    if (!Objects.equals(product.getId(), version.getProductId())
        || !TechnicalDataSubmissionState.submitted(version.getVersionStatus()))
      throw new IllegalArgumentException("价格提交版本已失效");
    String fingerprint =
        codec.fingerprint(
            version,
            codec.readReferenceSnapshot(version.getReferenceSnapshotJson()),
            technical.findPackageItems(version.getId()),
            technical.findAuxItems(version.getId()),
            technical.findSalaryItems(version.getId()));
    if (!Objects.equals(fingerprint, version.getContentFingerprint()))
      throw new IllegalArgumentException("价格提交内容与冻结指纹不一致");
    var content = codec.prices(version);
    List<PriceItem> formulas =
        content == null
            ? List.of()
            : content.items().stream()
                .filter(row -> Set.of("MANUAL", "REFERENCE").contains(row.entryMode())).toList();
    // 老补录按件发布失败，重算已改为真实 U9 料号。只有本次所有出现位置都采用
    // 同一参考料号和单位时才退出旧公式；正式料号仍须通过原价格准备和缺价检查。
    if (formulas.stream().anyMatch(TechnicalPriceCorrectionService::drawingReference)) {
      var used = costingRows.currentDrawingPurchases(oaNo, itemId, month, task.getApplicableOrgCode());
      formulas = formulas.stream().filter(row -> !restoredReference(row, used)).toList();
    }
    for (var row : formulas) {
      var owner = ownership.personal(product.getId(),row,businessUnit);
      if (owner == null
          || !Objects.equals(owner.productId(), product.getId())
          || !Objects.equals(owner.versionId(), version.getId()))
        throw new IllegalArgumentException("料号原补录来源已变化：" + row.materialNo());
    }
    return new Scope(oaNo, itemId, month, businessUnit, task, product, version, formulas);
  }

  private static boolean drawingReference(PriceItem row) {
    return "REFERENCE".equals(row.entryMode()) && row.reference() != null && row.materialNo() != null
        && row.materialNo().startsWith("DRAW-P") && row.reference().materialNo() != null
        && !row.reference().materialNo().isBlank() && !row.reference().materialNo().equals(row.materialNo());
  }

  static boolean restoredReference(PriceItem row, List<BomCostingRowMapper.DrawingPurchase> used) {
    if (!drawingReference(row)) return false;
    var occurrences = used.stream().filter(r -> row.materialNo().equals(r.declaredCode())).toList();
    return !occurrences.isEmpty() && occurrences.stream().allMatch(r ->
        row.reference().materialNo().equals(r.materialCode()) && r.unit() != null
            && com.sanhua.marketingcost.service.electronicdrawing.DrawingPurchaseUsage.unit(r.unit()) != null
            && TechnicalDataPricePublication.compatibleReferenceUnit(r.unit(), row.reference().unit()));
  }
}
