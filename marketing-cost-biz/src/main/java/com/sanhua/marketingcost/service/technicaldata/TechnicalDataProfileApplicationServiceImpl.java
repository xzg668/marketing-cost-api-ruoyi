package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataProfileResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataProfileUpdateRequest;
import com.sanhua.marketingcost.entity.QuoteTechDataVersion;
import com.sanhua.marketingcost.entity.QuoteTechModule;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import java.math.BigDecimal;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.ProductFees;
import java.time.LocalDateTime;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import com.sanhua.marketingcost.service.platematerial.PlateMaterialSnapshot;

@Service
public class TechnicalDataProfileApplicationServiceImpl
    implements TechnicalDataProfileApplicationService {
  private final TechnicalDataUnchangedModuleReuse reuse;

  private final TechnicalDataSharedModules sharedModules;
  private final TechnicalDataProfileRepository repository;
  private final TechnicalDataSourceSnapshotFactory snapshotFactory;
  private final TechnicalDataVersionContentCodec contentCodec;
  private final TechnicalDataPlateMaterialProfile plateMaterials;

  public TechnicalDataProfileApplicationServiceImpl(
      TechnicalDataProfileRepository repository, TechnicalDataSourceSnapshotFactory snapshotFactory,
      TechnicalDataVersionContentCodec contentCodec, TechnicalDataSharedModules sharedModules,
      TechnicalDataPlateMaterialProfile plateMaterials, TechnicalDataUnchangedModuleReuse reuse) {
    this.reuse = reuse;
    this.plateMaterials = plateMaterials;
    this.sharedModules = sharedModules;
    this.repository = repository;
    this.snapshotFactory = snapshotFactory;
    this.contentCodec = contentCodec;
  }

  @Override
  public java.util.List<String> validateCurrent(QuoteTechProduct product, QuoteTechDataVersion version) {
    var issues=new java.util.ArrayList<String>();
    boolean feesOnly = sharedModules.isRequestedFeeProduct(product);
    if(!feesOnly && !java.util.Set.of("标准品","非标品").contains(java.util.Objects.toString(version.getProductProperty(),"")))
      issues.add("产品属性必须为标准品或非标品");
    TechnicalDataProductFeeRules.validate(contentCodec.productFees(version)).forEach(issue->issues.add(issue.message()));
    if(!feesOnly && !reuse.unchanged(product,version,"PROFILE")) issues.addAll(plateMaterials.validateCurrent(product,version));
    return java.util.List.copyOf(issues);
  }

  @Override
  public Prepared previewInput(QuoteTechProduct product,TechnicalDataProfileUpdateRequest request) {
    boolean feesOnly = sharedModules.isRequestedFeeProduct(product);
    var command=normalize(product.getId(),request,feesOnly);
    var material=feesOnly ? null : plateMaterials.save(product,request.getPlateMaterial(),request.getExpectedPlateMaterialRevision());
    return new Prepared(command.productProperty(),command.fees(),material);
  }

  @Override
  @Transactional(isolation = Isolation.READ_COMMITTED)
  @RefreshPendingInputs(modules={"PROFILE","PACKAGE","AUXILIARY","SOLDER","MANUFACTURING","PRICE","NET_LOSS"},productArgument=0)
  public TechnicalDataProfileResponse save(
      Long productId,
      TechnicalDataProfileUpdateRequest request,
      TechnicalDataActor actor) {
    requireActor(actor);
    if (productId == null || productId <= 0) throw invalid("productId必须大于0");
    if (request == null) throw invalid("请求体不能为空");

    QuoteTechProduct found = repository.findProduct(productId)
        .orElseThrow(() -> error(
            TechnicalDataTaskErrorCode.PRODUCT_NOT_FOUND, "技术资料产品不存在"));
    QuoteTechTask task = repository.lockTask(found.getTaskId())
        .orElseThrow(() -> error(TechnicalDataTaskErrorCode.TASK_NOT_FOUND, "技术资料任务不存在"));
    QuoteTechProduct product = repository.lockProduct(productId).orElseThrow();
    if (product.getCurrentEditVersionId() != null) repository.lockVersion(product.getCurrentEditVersionId()).orElseThrow();
    requireEditable(task, product, actor);
    if (!Integer.valueOf(2).equals(product.getContentSchemaVersion())) {
      throw forbidden("历史补录版本仅可查看，请通过当前产品核算检查进入新补录流程");
    }
    QuoteTechModule profileModule = repository.lockProfileModule(product.getId())
        .orElseThrow(() -> error(
            TechnicalDataTaskErrorCode.PERSISTENCE_CONFLICT, "产品缺少PROFILE模块"));
    if (!actor.canEditModule(task, profileModule)
        || actor.canFillUnassignedProductFee(task, profileModule)
            && !actor.canSubmitUnassignedProductFees(task, repository.lockModules(product.getId()))) {
      throw forbidden("当前产品资料模块未分派给本人，或 OA 分派尚未确认");
    }
    boolean feesOnly = TechnicalDataSharedModules.isRequestedFeeModule(profileModule);
    Command command = normalize(productId, request, feesOnly);
    if (!Objects.equals(product.getRowVersion(), command.expectedVersion())) {
      throw conflict(product.getRowVersion());
    }

    sharedModules.requireOwnership(productId, "PROFILE");
    if (!feesOnly && reuse.save(product, profileModule, request, actor.userId())) {
      var saved = repository.lockVersion(product.getCurrentEditVersionId()).orElseThrow();
      return response(product, saved, command.expectedVersion() + 1, saved.getUpdatedAt());
    }
    PlateMaterialSnapshot plateMaterial = feesOnly ? null : plateMaterials.save(product, request.getPlateMaterial(),
        request.getExpectedPlateMaterialRevision());
    LocalDateTime now = LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    QuoteTechDataVersion draft = product.getCurrentEditVersionId() == null
        ? createDraft(product, command, plateMaterial, actor, now)
        : updateDraft(product, command, plateMaterial, actor, now);

    if (repository.updateProfileModule(
        profileModule.getId(), draft.getId(), profileModule.getRowVersion(), now) != 1) {
      throw conflict(command.expectedVersion());
    }
    if (repository.updateProductProfilePointer(
        product.getId(), draft.getId(), command.expectedVersion(), now) != 1) {
      throw conflict(command.expectedVersion());
    }
    if ("PENDING".equals(task.getTaskStatus())) {
      repository.markTaskInProgress(task.getId(), actor.userId(), now);
    }
    return response(product, draft, command.expectedVersion() + 1, now);
  }

  private QuoteTechDataVersion createDraft(
      QuoteTechProduct product,
      Command command,
      PlateMaterialSnapshot plateMaterial,
      TechnicalDataActor actor,
      LocalDateTime now) {
    QuoteTechDataVersion draft = new QuoteTechDataVersion();
    draft.setProductId(product.getId());
    draft.setContentSchemaVersion(product.getContentSchemaVersion() == null
        ? 1 : product.getContentSchemaVersion());
    draft.setVersionNo(1);
    draft.setVersionStatus(QuoteTechDataVersion.STATUS_DRAFT);
    draft.setProductModel(snapshotFactory.readProfile(product.getSourceSnapshotJson()).productModel());
    draft.setProductProperty(command.productProperty());
    draft.setNewProductFlag(Boolean.TRUE.equals(snapshotFactory.readProfile(product.getSourceSnapshotJson()).newProduct()) ? 1 : 0);
    draft.setProductFeesJson(contentCodec.productFeesJson(command.fees()));
    draft.setPlateMaterialJson(contentCodec.plateMaterialJson(plateMaterial));
    draft.setPackageTotalAmount(BigDecimal.ZERO);
    draft.setAuxiliaryTotalAmount(BigDecimal.ZERO);
    draft.setSalaryTotalAmount(BigDecimal.ZERO);
    draft.setRowVersion(0);
    draft.setCreatedBy(actor.userId());
    draft.setUpdatedBy(actor.userId());
    draft.setCreatedAt(now);
    draft.setUpdatedAt(now);
    return repository.insertVersion(draft);
  }

  private QuoteTechDataVersion updateDraft(
      QuoteTechProduct product,
      Command command,
      PlateMaterialSnapshot plateMaterial,
      TechnicalDataActor actor,
      LocalDateTime now) {
    QuoteTechDataVersion draft = repository.lockVersion(product.getCurrentEditVersionId())
        .orElseThrow(() -> error(
            TechnicalDataTaskErrorCode.PERSISTENCE_CONFLICT, "产品当前编辑版本不存在"));
    if (!Objects.equals(draft.getProductId(), product.getId())) {
      throw error(TechnicalDataTaskErrorCode.PERSISTENCE_CONFLICT, "产品当前编辑版本归属错误");
    }
    if (!QuoteTechDataVersion.STATUS_DRAFT.equals(draft.getVersionStatus())) {
      throw error(
          TechnicalDataTaskErrorCode.VERSION_CONFLICT,
          "当前版本已" + draft.getVersionStatus() + "，不能继续修改");
    }
    int draftVersion = draft.getRowVersion();
    draft.setProductModel(snapshotFactory.readProfile(product.getSourceSnapshotJson()).productModel());
    if (command.productProperty() != null) draft.setProductProperty(command.productProperty());
    draft.setNewProductFlag(Boolean.TRUE.equals(snapshotFactory.readProfile(product.getSourceSnapshotJson()).newProduct()) ? 1 : 0);
    draft.setProductFeesJson(contentCodec.productFeesJson(command.fees()));
    if (command.productProperty() != null) draft.setPlateMaterialJson(contentCodec.plateMaterialJson(plateMaterial));
    draft.setUpdatedBy(actor.userId());
    if (repository.updateDraftProfile(draft, draftVersion, now) != 1) {
      throw conflict(product.getRowVersion());
    }
    draft.setRowVersion(draftVersion + 1);
    draft.setUpdatedAt(now);
    return draft;
  }

  private void requireEditable(
      QuoteTechTask task, QuoteTechProduct product, TechnicalDataActor actor) {
    if (!actor.canAccessTask(task)) {
      throw forbidden("OA 协作会话不允许批量修改产品");
    }
    if (!Objects.equals(task.getActiveFlag(), 1) || !Objects.equals(product.getActiveFlag(), 1)) {
      throw forbidden("历史任务只能查看，不能修改");
    }

  }

  private Command normalize(Long productId, TechnicalDataProfileUpdateRequest request, boolean feesOnly) {
    if (productId == null || productId <= 0) throw invalid("productId必须大于0");
    if (request == null) throw invalid("请求体不能为空");
    if (!request.getUnknownFields().isEmpty()) {
      throw invalid("OA只读字段或未知字段不能修改："
          + String.join(",", request.getUnknownFields().keySet()));
    }
    String property = feesOnly ? null : request.getProductProperty();
    if (!feesOnly && !"标准品".equals(property) && !"非标品".equals(property)) {
      throw invalid("产品属性只能为标准品或非标品");
    }
    ProductFees fees;
    try {
      fees = TechnicalDataProductFeeRules.parse(request.getHasAdditionalFees(),
          request.getUnitToolingFee(), request.getUnitMouldFee(), request.getUnitCertificationFee(),
          request.getUnitDepreciationFee());
    } catch (IllegalArgumentException exception) {
      throw invalid(exception.getMessage());
    }
    Integer expectedVersion = request.getExpectedVersion();
    if (expectedVersion == null || expectedVersion < 0) {
      throw invalid("expectedVersion必须大于等于0");
    }
    return new Command(
        productId, property, fees, expectedVersion);
  }

  private TechnicalDataProfileResponse response(
      QuoteTechProduct product, QuoteTechDataVersion version, int expectedVersion, LocalDateTime updatedAt) {
    ProductFees fees = contentCodec.productFees(version);
    return new TechnicalDataProfileResponse(
        version.getId(), version.getVersionNo(), version.getVersionStatus(),
        version.getProductModel(), version.getProductProperty(),
        snapshotFactory.readProfile(product.getSourceSnapshotJson()).newProduct(),
        fees.includesNewToolingMouldCertificationFee(), TechnicalDataProductFeeRules.display(fees.unitToolingFee()),
        TechnicalDataProductFeeRules.display(fees.unitMouldFee()), TechnicalDataProductFeeRules.display(fees.unitCertificationFee()),
        TechnicalDataProductFeeRules.display(fees.unitDepreciationFee()), fees.encodingVersion(), expectedVersion,
        version.getRowVersion(), updatedAt, plateMaterials.savedView(version));
  }

  private void requireActor(TechnicalDataActor actor) {
    if (actor == null || actor.userId() == null || actor.userId() <= 0) {
      throw forbidden("当前登录用户无效");
    }
  }

  private TechnicalDataTaskException conflict(int currentVersion) {
    return error(
        TechnicalDataTaskErrorCode.VERSION_CONFLICT,
        "数据已被其他会话修改，请刷新后重试；当前版本=" + currentVersion);
  }

  private TechnicalDataTaskException invalid(String message) {
    return error(TechnicalDataTaskErrorCode.INVALID_REQUEST, message);
  }

  private TechnicalDataTaskException forbidden(String message) {
    return error(TechnicalDataTaskErrorCode.FORBIDDEN, message);
  }

  private TechnicalDataTaskException error(
      TechnicalDataTaskErrorCode code, String message) {
    return new TechnicalDataTaskException(code, message);
  }

  private record Command(
      Long productId,
      String productProperty,
      ProductFees fees,
      int expectedVersion) {}
}
