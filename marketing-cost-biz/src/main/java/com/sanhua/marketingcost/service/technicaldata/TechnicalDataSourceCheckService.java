package com.sanhua.marketingcost.service.technicaldata;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.dto.priceprepare.PricePrepareCalculationResult;
import com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateResult;
import com.sanhua.marketingcost.entity.PricePrepareBatch;
import com.sanhua.marketingcost.entity.PricePrepareItem;
import com.sanhua.marketingcost.mapper.PricePrepareBatchMapper;
import com.sanhua.marketingcost.mapper.PricePrepareItemMapper;
import com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateRequest;
import com.sanhua.marketingcost.entity.QuoteCostingWorkspace;
import com.sanhua.marketingcost.enums.QuotePriceScenarioType;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.service.PricePrepareService;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkflowContextPort;
import com.sanhua.marketingcost.service.quotebom.CurrentU9BomGateway;
import com.sanhua.marketingcost.service.quotebom.CurrentU9BomResult;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.NoTransactionException;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

/** 只把实际来源转换为补录前提，不创建待办、不把查询错误当作缺资料。 */
@Service
public class TechnicalDataSourceCheckService {
  public record Check(List<TechnicalDataSourceFact> facts, Map<String, Object> evidence) {}
  private final QuoteTechnicalDataRepository technicalData;
  private final TechnicalDataPriceRequirements priceRequirements;
  private final TechnicalDataPriceOwnership priceOwnership;
  private final TechnicalDataPublicSourceCheck publicSources;
  private final PricePrepareService prices;
  private final OaMessageCodec codec;
  @org.springframework.beans.factory.annotation.Autowired
  private PricePrepareBatchMapper preparedBatches;
  @org.springframework.beans.factory.annotation.Autowired
  private PricePrepareItemMapper preparedItems;

  public TechnicalDataSourceCheckService(TechnicalDataPublicSourceCheck publicSources,
      PricePrepareService prices, OaMessageCodec codec, QuoteTechnicalDataRepository technicalData,
      TechnicalDataPriceRequirements priceRequirements, TechnicalDataPriceOwnership priceOwnership) {
    this.publicSources=publicSources; this.prices=prices; this.codec=codec;
    this.technicalData=technicalData; this.priceRequirements=priceRequirements; this.priceOwnership=priceOwnership;
  }

  public Check check(QuoteBomReadContext context, QuoteCostingWorkspace workspace) {
    return check(context, workspace, null, null);
  }

  public Check check(QuoteBomReadContext context, QuoteCostingWorkspace workspace,
      String prepareNo, String sourceRevision) {
    return checkSources(context, workspace, null, PriceScope.CURRENT, prepareNo, sourceRevision);
  }

  /** 仅已存在的补录任务可沿用原月份。新任务和正式核算仍检查生效月份。 */
  Check checkForDispatch(QuoteBomReadContext context, QuoteCostingWorkspace workspace) {
    return checkSources(context, workspace, null, PriceScope.DISPATCH, null, null);
  }

  public Check preview(QuoteBomReadContext context, QuoteCostingWorkspace workspace,
      java.util.Set<TechnicalDataModuleType> selected) {
    return checkSources(context, workspace, selected, PriceScope.PREVIEW, null, null);
  }

  private enum PriceScope { CURRENT, DISPATCH, PREVIEW }

  private Check checkSources(QuoteBomReadContext context, QuoteCostingWorkspace workspace,
      java.util.Set<TechnicalDataModuleType> selected, PriceScope scope,
      String prepareNo, String sourceRevision) {
    List<TechnicalDataSourceFact> facts = new ArrayList<>(selected == null
        ? publicSources.checkDataSources(context) : publicSources.checkDataSources(context, selected));
    Map<String, Object> evidence = new LinkedHashMap<>();
    if (selected == null || selected.contains(TechnicalDataModuleType.PRICE)) {
      facts.add(checkPrice(context, workspace, evidence, scope, prepareNo, sourceRevision));
    }
    return new Check(List.copyOf(facts), Map.copyOf(evidence));
  }

  private TechnicalDataSourceFact checkPrice(QuoteBomReadContext context, QuoteCostingWorkspace workspace,
      Map<String, Object> evidence, PriceScope scope, String prepareNo, String sourceRevision) {
    try {
      var direct = priceRequirements == null ? null : priceRequirements.compressorPrice(context, null);
      if (direct != null) {
        var row = direct.items().getFirst();
        evidence.put("PRICE", direct);
        var availability = switch (row.status()) {
          case "MISSING" -> TechnicalDataAvailability.MISSING;
          case "AVAILABLE" -> TechnicalDataAvailability.AVAILABLE;
          case "WAIT_FINANCE_RATIO" -> TechnicalDataAvailability.UNCONFIRMED;
          default -> TechnicalDataAvailability.ERROR;
        };
        return fact(context, TechnicalDataModuleType.PRICE, availability,
            "OEM_COMPRESSOR_PRICE_" + row.status(), row.message(), direct.fingerprint());
      }
      if (workspace == null || workspace.getCurrentBomBuildBatchId() == null) {
        return fact(context, TechnicalDataModuleType.PRICE, TechnicalDataAvailability.UNCONFIRMED,
            "PRICE_BOM_NOT_READY", "先确定本产品实际 BOM 及计价物料，再检查价格", null);
      }
      var request = new PricePrepareGenerateRequest();
      request.setOaNo(context.oaNo());
      request.setOaFormItemId(context.oaFormItemId());
      request.setTopProductCode(context.productCode());
      request.setTopProductCodes(List.of(context.productCode()));
      request.setPeriodMonth(context.accountingMonth());
      request.setBusinessUnitType(context.businessUnitType());
      request.setScenarioType(QuotePriceScenarioType.OA_LOCKED);
      var result = preparedResult(context, workspace, prepareNo, sourceRevision);
      var product = technicalData.findActiveProduct(context.oaFormItemId(), context.accountingMonth());
      if (result == null) {
        boolean useTaskMonth = scope == PriceScope.PREVIEW || (scope == PriceScope.DISPATCH && product.isPresent());
        result = useTaskMonth ? prices.calculateForTechnical(request) : prices.calculate(request);
      }
      if (result == null || result.getSummary() == null || "FAILED".equals(result.getSummary().getStatus())
          || result.getItems().stream().anyMatch(row -> "FAILED".equals(row.getStatus()))) {
        return fact(context, TechnicalDataModuleType.PRICE, TechnicalDataAvailability.ERROR,
            "PRICE_CHECK_FAILED", "价格检查失败，不能据此分派缺价任务", null);
      }
      var gaps = TechnicalDataPriceRequirements.technicalGaps(result);
      var additional = product.map(value -> priceRequirements.checkModuleReferences(
          technicalData.findTask(value.getTaskId()).orElseThrow(), value)).orElse(null);
      if (additional != null) evidence.put("PRICE_MODULE_REFERENCES", additional);
      var priceEvidence = Map.of("source", "PricePrepareService", "bomBatch", workspace.getCurrentBomBuildBatchId(),
          "items", result.getItems().stream().map(row -> List.of(Objects.toString(row.getSettlementKey(), ""),
              Objects.toString(row.getMaterialCode(), ""), Objects.toString(row.getUnitPrice(), ""), Objects.toString(row.getPriceSource(), ""))).toList(),
          "gaps", gaps.stream().map(row -> List.of(Objects.toString(row.getGapMaterialCode(), ""),
              Objects.toString(row.getGapType(), ""), Objects.toString(row.getReasonCode(), ""))).toList());
      evidence.put("PRICE", priceEvidence);
      String reference = "PricePrepareService:" + codec.canonicalHash(priceEvidence);
      boolean unresolved = gaps.stream().anyMatch(gap -> !TechnicalDataPriceRequirements.confirmedMissingPriceGap(gap));
      var missingCodes = new java.util.HashSet<String>();
      // 各物料分别判定：其他材料的结构/选供异常不能吞掉已经确认的技术补价需求。
      gaps.stream().filter(TechnicalDataPriceRequirements::confirmedMissingPriceGap)
          .forEach(gap -> missingCodes.add(gap.getGapMaterialCode()));
      if (additional != null) additional.items().stream().filter(row -> "MISSING".equals(row.status()))
          .forEach(row -> missingCodes.add(row.materialNo()));
      if (!missingCodes.isEmpty()) return fact(context, TechnicalDataModuleType.PRICE, TechnicalDataAvailability.MISSING,
          "PRICE_SOURCE_MISSING", "统一取价后仍有 " + missingCodes.size() + " 项物料缺少可用价格", reference);
      if (additional != null && !additional.issues().isEmpty()) {
        return fact(context, TechnicalDataModuleType.PRICE, TechnicalDataAvailability.ERROR,
            "PRICE_MODULE_CHECK_FAILED", String.join("；", additional.issues()), additional.fingerprint());
      }
      if (unresolved) return fact(context, TechnicalDataModuleType.PRICE, TechnicalDataAvailability.UNCONFIRMED,
          "PRICE_BASIS_UNCONFIRMED", "仍有取价范围、结构或来源冲突，请先在价格检查页处理", reference);
      if (result.getItems().isEmpty()) return fact(context, TechnicalDataModuleType.PRICE, TechnicalDataAvailability.UNCONFIRMED,
          "PRICE_ITEMS_NOT_READY", "尚无已确认的计价物料清单", reference);
      return fact(context, TechnicalDataModuleType.PRICE, TechnicalDataAvailability.AVAILABLE,
          "PRICE_SOURCE_AVAILABLE", "本次计价物料已有可用价格，无需补价", reference);
    } catch (com.sanhua.marketingcost.service.EffectiveTechnicalDataException exception) {
      // 资料未提交等业务阻断来自共用事务，必须交给上层返回原原因；吞掉后提交会变成回滚异常。
      throw exception;
    } catch (RuntimeException exception) {
      // 参与者已标记回滚时保留原始异常，让产品级只读边界回滚；否则提交会掩盖真正原因。
      if (transactionMarkedForRollback()) throw exception;
      return fact(context, TechnicalDataModuleType.PRICE, TechnicalDataAvailability.ERROR,
          "PRICE_QUERY_FAILED", "价格来源查询失败，请核实后重新检查", null);
    }
  }

  private PricePrepareCalculationResult preparedResult(
      QuoteBomReadContext context, QuoteCostingWorkspace workspace, String prepareNo, String sourceRevision) {
    if (prepareNo == null || sourceRevision == null || !prepareNo.equals(workspace.getCurrentPrepareNo())) return null;
    var batch = preparedBatches.selectOne(Wrappers
        .lambdaQuery(PricePrepareBatch.class)
        .eq(PricePrepareBatch::getPrepareNo, prepareNo));
    if (batch == null || !"SUCCESS".equals(batch.getStatus()) || !"OA_LOCKED".equals(batch.getScenarioType())
        || !Integer.valueOf(0).equals(batch.getGapCount())
        || !Objects.equals(batch.getSourceRevision(), sourceRevision)
        || !Objects.equals(batch.getOaFormItemId(), context.oaFormItemId())
        || !Objects.equals(batch.getOaNo(), context.oaNo())
        || !Objects.equals(batch.getPeriodMonth(), context.accountingMonth())
        || !Objects.equals(batch.getBusinessUnitType(), context.businessUnitType())
        || !Objects.equals(batch.getTopProductCode(), context.productCode())) return null;

    var items = preparedItems.selectList(Wrappers
        .lambdaQuery(PricePrepareItem.class)
        .select(PricePrepareItem::getStatus,
            PricePrepareItem::getSettlementKey,
            PricePrepareItem::getMaterialCode,
            PricePrepareItem::getUnitPrice,
            PricePrepareItem::getPriceSource)
        .eq(PricePrepareItem::getPrepareNo, prepareNo)
        .eq(PricePrepareItem::getOaNo, context.oaNo())
        .eq(PricePrepareItem::getOaFormItemId, context.oaFormItemId())
        .eq(PricePrepareItem::getPeriodMonth, context.accountingMonth())
        .eq(PricePrepareItem::getTopProductCode, context.productCode())
        .eq(PricePrepareItem::getBusinessUnitType, context.businessUnitType())
        .eq(PricePrepareItem::getCurrentFlag, 1)
        .orderByAsc(PricePrepareItem::getId));
    if (items.isEmpty() || !Objects.equals(batch.getTotalCount(), items.size())
        || items.stream().anyMatch(item -> !"READY".equals(item.getStatus()) || item.getUnitPrice() == null)) return null;
    var result = new PricePrepareCalculationResult();
    var summary = new PricePrepareGenerateResult();
    summary.setStatus(batch.getStatus());
    result.setSummary(summary);
    result.setItems(items);
    return result;
  }

  private boolean transactionMarkedForRollback() {
    try {
      return TransactionAspectSupport.currentTransactionStatus().isRollbackOnly();
    } catch (NoTransactionException ignored) {
      return false;
    }
  }

  private TechnicalDataSourceFact fact(QuoteBomReadContext context, TechnicalDataModuleType type,
      TechnicalDataAvailability availability, String code, String reason, String reference) {
    return new TechnicalDataSourceFact(type, availability, code,
        reason == null || reason.isBlank() ? "来源检查尚未取得有效结论" : reason, reference, context.scanAt());
  }
}
