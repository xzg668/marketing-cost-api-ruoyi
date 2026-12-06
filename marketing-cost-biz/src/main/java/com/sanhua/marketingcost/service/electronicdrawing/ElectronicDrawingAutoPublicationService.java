package com.sanhua.marketingcost.service.electronicdrawing;

import com.sanhua.marketingcost.entity.QuoteBomSupplementVersion;
import com.sanhua.marketingcost.mapper.QuoteBomSupplementVersionMapper;
import com.sanhua.marketingcost.service.quotebom.ApprovedElectronicBomRawSnapshotPublisher;
import com.sanhua.marketingcost.service.quotebom.ApprovedElectronicBomRawSnapshotPublisher.PublicationContext;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/** 已完成料号解析及组树的电子图库 BOM，通过补录审批和报价确认门槛后由系统发布。 版本生效、原始层快照、缺口关闭、产品和报价关联放行处于同一事务，任一步失败整体回滚。 */
@Service
public class ElectronicDrawingAutoPublicationService {

  private final ElectronicDrawingWorkflowContextPort contextPort;
  private final QuoteBomSupplementVersionMapper versionMapper;
  private final ElectronicDrawingSourceNodeRepository sourceNodeRepository;
  private final ApprovedElectronicBomRawSnapshotPublisher rawSnapshotPublisher;
  private final com.sanhua.marketingcost.service.EffectiveTechnicalDataQueryService technicalData;
  private final ElectronicDrawingBomScope scope;
  private final ElectronicDrawingSupplyAcceptance supplyAcceptance;

  public ElectronicDrawingAutoPublicationService(
      ElectronicDrawingWorkflowContextPort contextPort,
      QuoteBomSupplementVersionMapper versionMapper,
      ElectronicDrawingSourceNodeRepository sourceNodeRepository,
      ApprovedElectronicBomRawSnapshotPublisher rawSnapshotPublisher,
      com.sanhua.marketingcost.service.EffectiveTechnicalDataQueryService technicalData,
      ElectronicDrawingBomScope scope, ElectronicDrawingSupplyAcceptance supplyAcceptance) {
    this.contextPort = contextPort;
    this.versionMapper = versionMapper;
    this.sourceNodeRepository = sourceNodeRepository;
    this.rawSnapshotPublisher = rawSnapshotPublisher;
    this.technicalData = technicalData;
    this.scope = scope;
    this.supplyAcceptance = supplyAcceptance;
  }

  @Transactional(rollbackFor = Exception.class)
  public PublicationResult publish(
      Long workflowId, String businessUnitType, String orgCode, String accountingMonth) {
    ElectronicDrawingWorkContext context =
        contextPort.load(workflowId, businessUnitType, orgCode, accountingMonth);
    validateIdentity(context);
    String blocked = blockingReason(context);
    if (blocked != null) throw new IllegalStateException(blocked);
    QuoteBomSupplementVersion version = requireVersion(context);

    if (context.published()) {
      requireAlreadyPublished(version, context);
      String batchId = rawSnapshotPublisher.publish(publicationContext(context));
      ElectronicDrawingWorkContext refreshed =
          contextPort.completePublication(
              context,
              version.getCompositionFingerprint(),
              LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE));
      return new PublicationResult(refreshed, batchId, true);
    }
    if (!ElectronicDrawingWorkflowStage.COMPOSED.equals(context.workflowStage())) {
      throw new IllegalStateException("电子图库混合 BOM 尚未合成，不能自动发布");
    }
    ensureResolvedScope(context, version);
    String fingerprint = required(version.getCompositionFingerprint(), "混合 BOM 指纹");

    if (!"APPROVED".equals(version.getVersionStatus())) {
      if (!"DRAFT".equals(version.getVersionStatus())) {
        throw new IllegalStateException("电子图库源版本当前状态不能自动发布：" + version.getVersionStatus());
      }
      approve(version, context);
    }
    String batchId = rawSnapshotPublisher.publish(publicationContext(context));
    LocalDateTime now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    ElectronicDrawingWorkContext published =
        contextPort.completePublication(context, fingerprint, now);
    return new PublicationResult(published, batchId, false);
  }

  public boolean isPublished(ElectronicDrawingWorkContext context) {
    return context != null && context.published() && supplyBlock(context) == null;
  }

  /** 与正式核算共用已审批、财务确认及输入完整性门槛，不能由组树成功绕过补录流程。 */
  public String blockingReason(ElectronicDrawingWorkContext context) {
    try {
      technicalData.resolve(context.oaFormItemId(), context.accountingMonth());
      return supplyBlock(context);
    } catch (com.sanhua.marketingcost.service.EffectiveTechnicalDataException exception) {
      return exception.getMessage();
    }
  }

  private String supplyBlock(ElectronicDrawingWorkContext context) {
    String state = supplyAcceptance.status(context.oaFormItemId(), context.accountingMonth(), context.sourceVersionId());
    if (state == null || "ACCEPTED".equals(state)) return null;
    return "WAIT_APPROVAL".equals(state) ? "技术资料待领导审批" : "图库用料尚未提交生效";
  }

  private QuoteBomSupplementVersion requireVersion(ElectronicDrawingWorkContext context) {
    if (context.sourceVersionId() == null) {
      throw new IllegalStateException("电子图库报价产品缺少源版本");
    }
    QuoteBomSupplementVersion version = versionMapper.selectById(context.sourceVersionId());
    boolean valid =
        version != null
            && Objects.equals(version.getId(), context.sourceVersionId())
            && Objects.equals(version.getPreparationId(), context.preparationId())
            && Objects.equals(version.getQuoteProductCode(), context.quoteProductCode())
            && Objects.equals(version.getPeriodMonth(), context.accountingMonth())
            && Objects.equals(version.getMaterialOrgCode(), context.materialOrgCode())
            && ElectronicDrawingSourceKind.isDrawing(version.getBomSource())
            && Objects.equals(version.getActiveFlag(), 1);
    if (!valid) throw new IllegalStateException("电子图库源版本与产品任务不一致");
    return version;
  }

  private void requireAlreadyPublished(
      QuoteBomSupplementVersion version, ElectronicDrawingWorkContext context) {
    if (!"APPROVED".equals(version.getVersionStatus())
        || !Objects.equals(version.getCompositionFingerprint(), context.compositionFingerprint())) {
      throw new IllegalStateException("电子图库产品任务与已发布源版本不一致");
    }
  }

  private void ensureResolvedScope(
      ElectronicDrawingWorkContext context, QuoteBomSupplementVersion version) {
    LocalDate date =
        version.getEffectiveFrom() == null
            ? YearMonth.parse(context.accountingMonth()).atDay(1)
            : version.getEffectiveFrom();
    var plan = scope.inspect(context, sourceNodeRepository.findByVersionId(version.getId()), date);
    if (!plan.pendingIds().isEmpty())
      throw new IllegalStateException("实际参与核算的图库物料仍未选择 U9 料号，不能自动发布");
    plan.branches().values().stream()
        .filter(branch -> branch.state() == ElectronicDrawingBomScope.State.ERROR || branch.state() == ElectronicDrawingBomScope.State.RECIPE_NEEDED)
        .findFirst()
        .ifPresent(
            branch -> {
              throw new IllegalStateException(branch.message());
            });
  }

  private void validateIdentity(ElectronicDrawingWorkContext context) {
    if (context == null || !"FULL_BOM".equals(context.primaryScope()) || !context.bomRequired()) {
      throw new IllegalArgumentException("当前报价产品不是电子图库完整 BOM 对象");
    }
  }

  private void approve(QuoteBomSupplementVersion version, ElectronicDrawingWorkContext context) {
    LocalDateTime now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    LocalDate reuseValidUntil =
        YearMonth.parse(context.accountingMonth()).atDay(1).plusMonths(6).minusDays(1);
    version.setVersionStatus("APPROVED");
    version.setActiveFlag(1);
    version.setReviewerUserId(0L);
    version.setReviewerName("系统");
    version.setReviewedAt(now);
    version.setReviewComment("电子图库混合 BOM 自动校验发布");
    version.setReuseValidUntil(reuseValidUntil);
    version.setEffectiveFrom(YearMonth.parse(context.accountingMonth()).atDay(1));
    version.setEffectiveTo(null);
    version.setUpdatedAt(now);
    if (versionMapper.updateById(version) != 1) {
      throw new IllegalStateException("电子图库 BOM 版本自动生效失败");
    }
  }

  private PublicationContext publicationContext(ElectronicDrawingWorkContext context) {
    return new PublicationContext(
        context.sourceVersionId(),
        context.quoteProductCode(),
        context.temporaryProductKey(),
        context.priceOrgCode(),
        context.businessUnitType(),
        context.accountingMonth());
  }

  private String required(String value, String label) {
    if (!StringUtils.hasText(value)) throw new IllegalStateException(label + "不能为空");
    return value.trim();
  }

  public record PublicationResult(
      ElectronicDrawingWorkContext context, String rawBatchId, boolean idempotent) {}
}
