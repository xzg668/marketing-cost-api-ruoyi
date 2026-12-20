package com.sanhua.marketingcost.service.supplier;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.SupplierSupplyRatioUpdateRequest;
import com.sanhua.marketingcost.entity.SupplierSupplyRatio;
import com.sanhua.marketingcost.entity.SupplierPriceDecision;
import com.sanhua.marketingcost.service.pricing.SupplierPriceSelectionService;
import com.sanhua.marketingcost.mapper.BusinessChangeLogMapper;
import com.sanhua.marketingcost.mapper.SupplierSupplyRatioMapper;
import com.sanhua.marketingcost.service.pricing.SupplierPriceReview;
import com.sanhua.marketingcost.service.pricing.SupplierPriceReviewMaterials;
import com.sanhua.marketingcost.service.pricing.SupplierQuickRatios;
import com.sanhua.marketingcost.service.pricing.SupplierRatioPricePolicy;
import com.sanhua.marketingcost.service.pricing.SupplierRatiosImported;
import com.sanhua.marketingcost.util.SupplierSupplyRatioNormalizeUtils;
import java.time.LocalDateTime;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.BeanUtils;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
public class SupplierSupplyRatioEditService {
  private final SupplierSupplyRatioMapper mapper;
  private final BusinessChangeLogMapper changes;
  private final SupplierSupplyRatioImportLock lock;
  private final ApplicationEventPublisher events;
  private final ObjectMapper json;

  public SupplierSupplyRatioEditService(SupplierSupplyRatioMapper mapper, BusinessChangeLogMapper changes,
      SupplierSupplyRatioImportLock lock, ApplicationEventPublisher events, ObjectMapper json) {
    this.mapper = mapper;
    this.changes = changes;
    this.lock = lock;
    this.events = events;
    this.json = json.copy().findAndRegisterModules();
  }

  @Transactional(rollbackFor = Exception.class)
  @com.sanhua.marketingcost.service.technicaldata.RefreshPendingInputs(modules={"PRICE"})
  public SupplierSupplyRatio update(long versionId, SupplierSupplyRatioUpdateRequest request,
      String businessUnitType, String operator) {
    String unit = SupplierSupplyRatioScope.require(businessUnitType);
    if (request == null) throw new IllegalArgumentException("请填写供货比例和取价规则");
    SupplierSupplyRatioNormalizeUtils.validateRatio(request.supplyRatio());
    String rule = StringUtils.hasText(request.selectionRule()) ? request.selectionRule().trim() : null;
    if (rule != null && rule.length() > 255) throw new IllegalArgumentException("取价规则最多255字符");

    // Serialize with imports too. An old version ID must never overwrite a newer correction.
    lock.acquire(unit);
    var previous = mapper.versionForUpdate(unit, versionId);
    if (previous == null || !Objects.equals(previous.getIsActive(), 1))
      throw new IllegalArgumentException("该供货关系不存在或已变更，请刷新列表后重新编辑");
    boolean sameRatio = previous.getSupplyRatio() == null || request.supplyRatio() == null
        ? previous.getSupplyRatio() == request.supplyRatio()
        : previous.getSupplyRatio().compareTo(request.supplyRatio()) == 0;
    if (sameRatio && Objects.equals(previous.getSelectionRule(), rule)) return previous;

    String actor = StringUtils.hasText(operator) ? operator.trim() : "system";
    LocalDateTime now = LocalDateTime.now();
    var next = version(previous, "MANUAL", "SSR-EDIT-" + UUID.randomUUID(), actor, now);
    next.setSupplyRatio(request.supplyRatio());
    next.setSelectionRule(rule);
    saveVersion(previous, next, actor, now, null, "手工修改供货比例或取价规则");
    events.publishEvent(new SupplierRatiosImported(unit, Set.of(next.getMaterialCode())));
    return next;
  }

  /** 报价只补本次有效候选。未报价的供方继续保留，不能走 Excel 的整组替换。 */
  @Transactional(rollbackFor = Exception.class)
  @com.sanhua.marketingcost.service.technicaldata.RefreshPendingInputs(modules={"PRICE"})
  public SupplierSupplyRatio chooseForQuote(SupplierPriceReview review, SupplierPriceReviewMaterials.Material material,
      String selectedCode, String actor) {
    if (!SupplierPriceSelectionService.SRM_PURCHASE.equals(review.scope().priceType()))
      throw new IllegalArgumentException("该物料不支持手工选择主供");
    String unit = SupplierSupplyRatioScope.require(review.scope().businessUnitType());
    lock.acquire(unit);
    var primary = saveChoice(review, material, selectedCode, actor, null);
    events.publishEvent(new SupplierRatiosImported(unit, Set.of(review.scope().materialCode())));
    return primary;
  }

  public record HighestChoice(SupplierPriceReview review, SupplierPriceReviewMaterials.Material material,
      SupplierPriceDecision decision) {
    public String materialCode() { return review.scope().materialCode(); }
  }
  public record HighestAssigned(String businessUnitType, Set<String> materialCodes) {}

  /** 同批物料只锁一次、刷新一次月价。工作台负责当前产品重取，不触发其他报价的导入重试。 */
  @Transactional(rollbackFor = Exception.class)
  @com.sanhua.marketingcost.service.technicaldata.RefreshPendingInputs(modules={"PRICE"})
  public void chooseHighestForQuote(List<HighestChoice> choices) {
    String unit = SupplierSupplyRatioScope.require(choices.getFirst().review().scope().businessUnitType());
    lock.acquire(unit);
    var codes = new LinkedHashSet<String>();
    for (var choice : choices) {
      var selected = choice.material().quickRatios().highestSupplierCode();
      var decision = choice.decision();
      if (selected == null || decision.getId() == null || !unit.equals(choice.review().scope().businessUnitType()))
        throw new IllegalArgumentException("未能核对最高价主供，请刷新后重试");
      saveChoice(choice.review(), choice.material(), selected, decision.getConfirmedBy(), decision.highestPriceBatchNo());
      codes.add(choice.materialCode());
    }
    events.publishEvent(new HighestAssigned(unit, Set.copyOf(codes)));
  }

  private SupplierSupplyRatio saveChoice(SupplierPriceReview review, SupplierPriceReviewMaterials.Material material,
      String selectedCode, String actor, String highestBatch) {
    var scope = review.scope();
    String unit = SupplierSupplyRatioScope.require(scope.businessUnitType());
    if (material.quickRatios() == null || !review.scopeKey().equals(material.scopeKey()))
      throw new IllegalArgumentException("当前供货关系不适用快速选择，请刷新或导入供货比率");
    var selected = review.candidates().stream().map(SupplierPriceReview.Candidate::price)
        .filter(price -> Objects.equals(price.supplierCode(), selectedCode)).findFirst()
        .orElseThrow(() -> new IllegalArgumentException("请选择本次有效报价中的供应商"));

    var current = mapper.currentMaterialRelations(unit, scope.materialCode());
    // 当前读重查整组，避免在财务刚补齐或其他报价员先保存时覆盖已知比例。
    var shares = SupplierQuickRatios.offer(review, current);
    if (!material.quickRatios().equals(shares)
        || highestBatch != null && !SupplierPriceSelectionService.matchesReview(review, current))
      throw new IllegalArgumentException("此物料已有供货比率或供货关系已变化，请刷新核对后再处理");
    var index = SupplierRatioPricePolicy.index(current);
    String batch = highestBatch == null ? "SSR-QUOTE-" + UUID.randomUUID() : highestBatch;
    String reason = (highestBatch == null ? "业务自行选择主供 " : "业务按确认时最高价选择主供 ")
        + selected.supplierName() + "（" + selectedCode + "），报价单 " + scope.oaNo();
    var now = LocalDateTime.now();
    SupplierSupplyRatio primary = null;
    for (var candidate : review.candidates()) {
      var price = candidate.price();
      var previous = SupplierRatioPricePolicy.match(index, price);
      var next = version(previous, "QUOTE_SELECT", batch, actor, now);
      if (previous == null) {
        next.setBusinessUnitType(unit);
        next.setMaterialCode(scope.materialCode());
        next.setMaterialName(material.materialName());
        next.setSpecModel(Objects.toString(material.model(), ""));
        next.setUnit(material.unit());
        next.setMaterialShape(material.materialShape());
        next.setSupplierName(price.supplierName());
        next.setIsActive(1);
        next.setDeleted(0);
      }
      next.setSupplierCode(SupplierSupplyRatioNormalizeUtils.normalizeToNull(price.supplierCode()));
      boolean chosen = selectedCode.equals(price.supplierCode());
      next.setSupplyRatio(chosen ? shares.selected() : shares.other());
      saveVersion(previous, next, actor, now, review, reason);
      if (chosen) primary = next;
    }
    return primary;
  }

  private SupplierSupplyRatio version(SupplierSupplyRatio previous, String source, String batch,
      String actor, LocalDateTime now) {
    var next = new SupplierSupplyRatio();
    if (previous != null) BeanUtils.copyProperties(previous, next);
    next.setId(null);
    next.setSourceType(source);
    next.setSourceBatchNo(batch);
    next.setImportFileName(null);
    next.setImportedBy(null);
    next.setImportedAt(null);
    next.setCreatedBy(actor);
    next.setCreatedAt(now);
    next.setUpdatedBy(actor);
    next.setUpdatedAt(now);
    return next;
  }

  private void saveVersion(SupplierSupplyRatio previous, SupplierSupplyRatio next, String actor,
      LocalDateTime now, SupplierPriceReview review, String reason) {
    if (previous != null && mapper.retireVersion(next.getBusinessUnitType(), previous.getId(), actor, now) != 1)
      throw new IllegalArgumentException("供货关系已变更，请刷新列表后重新编辑");
    if (mapper.insert(next) != 1 || next.getId() == null)
      throw new IllegalStateException("供货关系版本保存失败");
    var log = SupplierSupplyRatioChanges.version(previous, next, actor, now,
        review == null ? "FINANCE_EDIT" : "QUOTE_SELECT", reason, json);
    if (review != null) {
      log.setOaNo(review.scope().oaNo());
      log.setOaFormItemId(review.scope().oaFormItemId());
      log.setRequestId(review.fingerprint());
    }
    if (changes.insert(log) != 1) throw new IllegalStateException("供货关系变更日志保存失败");
  }
}
