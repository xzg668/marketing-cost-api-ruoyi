package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.service.costing.ProductPropertyResolver;
import com.sanhua.marketingcost.service.costing.QuoteItemOem;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSourceNodeRepository;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkflowContextPort;
import com.sanhua.marketingcost.service.quotebom.CurrentU9BomGateway;
import com.sanhua.marketingcost.service.quotebom.CurrentU9BomResult;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 只查公共 BOM、工资、包装和制造资料；不依赖价格生成，组树阶段可安全复用。 */
@Service
public class TechnicalDataPublicSourceCheck {
  static final String MANUFACTURING_WAIT_FINANCE = "MANUFACTURING_WAIT_FINANCE";
  private final com.sanhua.marketingcost.service.QuoteProductTypeResolveService productTypes;
  private final TechnicalBomSavedSourceQuery completeBoms;
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.service.costing.QuoteItemOemStore quoteItemOem;
  @org.springframework.beans.factory.annotation.Autowired
  private OemCompressorPricing compressors;
  private final TechnicalDataProductMaterialCheck productMaterials;
  private final TechnicalBomAbsenceQuery completeBomEntry;
  private final TechnicalDataSharedModules shared;
  private final CurrentU9BomGateway u9;
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.mapper.FinanceDirectWageMapper financeWages;
  private final TechnicalDataSalarySourceQuery salary;
  private final OaMessageCodec codec;
  private final ElectronicDrawingWorkflowContextPort drawingContexts;
  private final ElectronicDrawingSourceNodeRepository drawingSources;
  private final TechnicalDataManufacturingSourceQuery manufacturing;
  private final TechnicalDataPackageSourceCheck packaging;
  private final com.sanhua.marketingcost.service.NetLossRateQuery netLoss;
  private final com.sanhua.marketingcost.service.reprice.MonthlyRepriceBomReadScope repriceBom;
  private final com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingReusedManufacturing drawingReuse;

  public TechnicalDataPublicSourceCheck(
      CurrentU9BomGateway u9,
      TechnicalDataSalarySourceQuery salary,
      OaMessageCodec codec,
      ElectronicDrawingWorkflowContextPort drawingContexts,
      TechnicalDataManufacturingSourceQuery manufacturing,
      TechnicalDataPackageSourceCheck packaging,
      com.sanhua.marketingcost.service.NetLossRateQuery netLoss, TechnicalDataSharedModules shared,
      ElectronicDrawingSourceNodeRepository drawingSources,
      com.sanhua.marketingcost.service.reprice.MonthlyRepriceBomReadScope repriceBom,
      com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingReusedManufacturing drawingReuse,
      TechnicalBomSavedSourceQuery completeBoms, TechnicalBomAbsenceQuery completeBomEntry,
      com.sanhua.marketingcost.service.QuoteProductTypeResolveService productTypes,
      TechnicalDataProductMaterialCheck productMaterials) {
    this.productMaterials = productMaterials;
    this.productTypes = productTypes;
    this.completeBoms = completeBoms;
    this.completeBomEntry = completeBomEntry;
    this.drawingReuse = drawingReuse;
    this.repriceBom = repriceBom;
    this.shared = shared;
    this.u9 = u9;
    this.salary = salary;
    this.codec = codec;
    this.drawingContexts = drawingContexts;
    this.drawingSources = drawingSources;
    this.manufacturing = manufacturing;
    this.packaging = packaging;
    this.netLoss = netLoss;
  }

  /** BOM 组装和成本输入共同读取公共资料，价格在组树后的统一价格准备中检查。 */
  public List<TechnicalDataSourceFact> checkDataSources(QuoteBomReadContext context) {
    return repriceBom.facts(context, () -> checkSelectedSources(context));
  }

  public List<TechnicalDataSourceFact> checkDataSources(QuoteBomReadContext context,
      java.util.Set<TechnicalDataModuleType> selected) {
    // 部分事实不写入完整BOM事实缓存，避免后续正式读取被部分结果污染。
    return checkSelectedSources(context, java.util.Set.copyOf(selected));
  }

  private List<TechnicalDataSourceFact> checkSelectedSources(QuoteBomReadContext context) {
    return checkSelectedSources(context, java.util.EnumSet.allOf(TechnicalDataModuleType.class));
  }

  private List<TechnicalDataSourceFact> checkSelectedSources(QuoteBomReadContext context,
      java.util.Set<TechnicalDataModuleType> selected) {
    // 待办预览及其下游组树都可能从这里核对来源，只读事务不能补建或锁定 U9 月度快照。
    return checkSelectedSources(context, selected,
        TransactionSynchronizationManager.isCurrentTransactionReadOnly() ? u9::preview : u9::read);
  }

  /** Temporary checks share the source rules but cannot create/backfill U9 monthly cards. */
  public List<TechnicalDataSourceFact> previewDataSources(QuoteBomReadContext context) {
    var facts=new ArrayList<TechnicalDataSourceFact>();
    for(var type:TechnicalDataModuleType.values()) {
      if(type==TechnicalDataModuleType.PRICE) continue;
      try { facts.addAll(previewDataSources(context,java.util.Set.of(type))); }
      catch(RuntimeException error) { facts.add(fact(context,type,TechnicalDataAvailability.ERROR,
          "SOURCE_QUERY_FAILED","当前资料来源读取失败，请重新核实",null)); }
    }
    return List.copyOf(facts);
  }

  @org.springframework.transaction.annotation.Transactional(readOnly=true,propagation=org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  public List<TechnicalDataSourceFact> previewDataSources(QuoteBomReadContext context,
      java.util.Set<TechnicalDataModuleType> selected) {
    return checkSelectedSources(context,java.util.Set.copyOf(selected),u9::preview);
  }

  private TechnicalDataSourceFact profile(QuoteBomReadContext context, QuoteItemOem option) {
    var result = productMaterials.profile(context, true, option);
    if (option.enabled() && ProductPropertyResolver.OEM_STANDARD_REFERENCE.equals(result.sourceReference())) {
      // 公共资料缺失时，仍优先按已提交的技术属性校验并取数。未提交草稿不覆盖 OEM 缺省值。
      var source = shared.find(TechnicalDataSharedModules.Scope.of(context), "PROFILE");
      if (source != null && TechnicalDataSubmissionState.submitted(source.versionStatus())) {
        return productMaterials.profile(context, true);
      }
    }
    return result;
  }

  private List<TechnicalDataSourceFact> checkSelectedSources(QuoteBomReadContext context,
      java.util.Set<TechnicalDataModuleType> selected,
      java.util.function.Function<QuoteBomReadContext, CurrentU9BomResult> originalReader) {
    List<TechnicalDataSourceFact> facts = new ArrayList<>();
    var option = quoteItemOem == null ? QuoteItemOem.ORDINARY : quoteItemOem.forItem(context.oaFormItemId());
    if (option.enabled() && compressors != null) {
      var purchase = compressors.resolve(context, option);
      if (purchase != null) {
        for (var module : TechnicalDataModuleType.values()) {
          if (!selected.contains(module) || module == TechnicalDataModuleType.PRICE) continue;
          facts.add(fact(context, module, TechnicalDataAvailability.AVAILABLE, QuoteItemOem.COMPRESSOR,
                  "OEM 压缩机按整机取价，无需补录" + module.displayName(), purchase.evidence()));
        }
        return List.copyOf(facts);
      }
    }
    if (option.enabled() && !selected.isEmpty()) {
      var remaining = java.util.EnumSet.copyOf(selected);
      if (remaining.remove(TechnicalDataModuleType.SOLDER)) {
        facts.add(fact(context, TechnicalDataModuleType.SOLDER, TechnicalDataAvailability.AVAILABLE,
            "OEM_SOLDER_EXCLUDED", "OEM 产品不单计焊料，无需补录", "OEM:" + context.oaFormItemId()));
      }
      if (remaining.remove(TechnicalDataModuleType.AUXILIARY)) {
        facts.add(option.auxiliaryRequired() ? productMaterials.auxiliary(context)
            : fact(context, TechnicalDataModuleType.AUXILIARY, TechnicalDataAvailability.AVAILABLE,
                "OEM_AUXILIARY_EXCLUDED", "OEM 产品已选择无需辅料", "OEM:" + context.oaFormItemId()));
      }
      selected = remaining;
    }
    boolean needsBom = selected.stream().anyMatch(type -> java.util.Set.of(TechnicalDataModuleType.PROFILE,
        TechnicalDataModuleType.DRAWING_BOM, TechnicalDataModuleType.AUXILIARY, TechnicalDataModuleType.SOLDER,
        TechnicalDataModuleType.PACKAGE, TechnicalDataModuleType.MANUFACTURING).contains(type));
    var productType = needsBom ? productTypes.resolve(context.productCode(), context.materialOrganizationCode()) : null;
    boolean bare = productType != null && productType.productType() == com.sanhua.marketingcost.enums.QuoteProductType.BARE;
    var originalBom = needsBom ? checkOriginalBom(context, facts, selected, bare, option, originalReader) : null;
    if (selected.contains(TechnicalDataModuleType.PACKAGE)) {
      TechnicalDataSourceFact source;
      try {
        var complete=originalBom==TechnicalDataAvailability.MISSING?completeBoms.read(context):null;
        source=complete==null?packaging.check(context,originalBom):packaging.checkRows(context,
            TechnicalBomPreparationSource.rows(complete.bom(),complete.version().getId(),"TECH_BOM_CHECK",context.scanAt()),
            "TECH_BOM:"+complete.version().getId()+":"+complete.fingerprint());
      } catch(RuntimeException error) {
        source=fact(context,TechnicalDataModuleType.PACKAGE,TechnicalDataAvailability.ERROR,
            "PACKAGE_SOURCE_ERROR","包装来源检查失败，请重试",null);
      }
      facts.add(bare && source.availability() == TechnicalDataAvailability.MISSING
          ? fact(context, TechnicalDataModuleType.PACKAGE, source.availability(), "BARE_PACKAGE_MISSING",
              source.reason(), source.sourceReference()) : source);
    }
    if (selected.contains(TechnicalDataModuleType.MANUFACTURING)) facts.add(checkManufacturing(context, originalBom));
    if (selected.contains(TechnicalDataModuleType.SALARY)) facts.add(checkSalary(context));
    if (selected.contains(TechnicalDataModuleType.NET_LOSS)) facts.add(checkNetLoss(context));
    return List.copyOf(facts);
  }

  private TechnicalDataAvailability checkOriginalBom(
      QuoteBomReadContext context, List<TechnicalDataSourceFact> facts,
      java.util.Set<TechnicalDataModuleType> selected, boolean bare, QuoteItemOem option,
      java.util.function.Function<QuoteBomReadContext, CurrentU9BomResult> originalReader) {
    CurrentU9BomResult result;
    try {
      result = repriceBom.original(context, () -> originalReader.apply(context));
    } catch (RuntimeException exception) {
      result = CurrentU9BomResult.error("U9 原始 BOM 查询失败，请核实来源后重查");
    }
    var status = result == null ? CurrentU9BomResult.Status.ERROR : result.status();
    var availability =
        switch (status) {
          case AVAILABLE -> TechnicalDataAvailability.AVAILABLE;
          case NOT_FOUND -> TechnicalDataAvailability.MISSING;
          default -> TechnicalDataAvailability.ERROR;
        };
    String reference =
        result == null
            ? null
            : codec.write(
                Map.of(
                    "source",
                    "U9",
                    "status",
                    status.name(),
                    "snapshotId",
                    Objects.toString(result.monthlySnapshotId(), ""),
                    "structureFingerprint",
                    Objects.toString(result.structureFingerprint(), "")));
    TechnicalBomSavedSourceQuery.Saved complete = null;
    String completeError = null;
    if (availability == TechnicalDataAvailability.MISSING) {
      try { complete = completeBoms.read(context); }
      catch (RuntimeException error) { completeError = Objects.toString(error.getMessage(), "完整BOM来源检查失败"); }
    }
    boolean checksMaterials = selected.contains(TechnicalDataModuleType.PROFILE)
        || selected.stream().anyMatch(TechnicalDataGalleryReturnMaterials.TYPES::contains);
    var entry = checksMaterials && availability == TechnicalDataAvailability.MISSING && complete == null && completeError == null
        ? completeBomEntry.read(context) : null;
    var savedDrawingRows = checksMaterials && availability == TechnicalDataAvailability.MISSING && complete == null
        ? repriceBom.drawingRows(context) : null;
    boolean localGallery = entry != null && "GALLERY".equals(entry.state());
    var drawing = checksMaterials && savedDrawingRows == null && complete == null && completeError == null
        && availability == TechnicalDataAvailability.MISSING
        ? materialDrawing(context, localGallery) : null;
    boolean gallery = savedDrawingRows != null || localGallery || drawing != null;
    for (var type :
        List.of(
            TechnicalDataModuleType.PROFILE,
            TechnicalDataModuleType.DRAWING_BOM,
            TechnicalDataModuleType.AUXILIARY,
            TechnicalDataModuleType.SOLDER)) {
      if (!selected.contains(type)) continue;
      if (type == TechnicalDataModuleType.PROFILE) {
        var profile = availability == TechnicalDataAvailability.ERROR ? null : profile(context, option);
        boolean publicProfile = profile != null && profile.availability() == TechnicalDataAvailability.AVAILABLE;
        if (publicProfile && shared.requestedFees(context.oaFormItemId(), context.accountingMonth()) != null) {
          facts.add(fact(context, type, TechnicalDataAvailability.MISSING, TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES,
              "本报价已申请补录新品单件费用", "JJB_PRODUCT_FEES:" + context.oaFormItemId() + ":" + context.accountingMonth()));
          continue;
        }
        if (profile != null) {
          facts.add(profile);
          continue;
        }
      }
      if (type == TechnicalDataModuleType.AUXILIARY
          && (availability == TechnicalDataAvailability.AVAILABLE || bare || gallery || complete != null)) {
        facts.add(productMaterials.auxiliary(context, complete == null ? null : complete.bom()));
        continue;
      }
      if ((availability == TechnicalDataAvailability.AVAILABLE || bare || gallery || complete != null) && type == TechnicalDataModuleType.SOLDER
          && availability != TechnicalDataAvailability.ERROR && completeError == null) {
        Long drawingVersion = drawing != null && drawing.compositionFingerprint() != null ? drawing.sourceVersionId() : null;
        facts.add(productMaterials.solder(context, result, complete, drawingVersion, savedDrawingRows));
        continue;
      }
      if (entry != null && entry.allowsEntry()
          && java.util.Set.of(TechnicalDataModuleType.AUXILIARY, TechnicalDataModuleType.SOLDER).contains(type)) {
        facts.add(fact(context, type, TechnicalDataAvailability.UNCONFIRMED, "TECH_BOM_WAITING",
            "上传或参考 BOM 后，系统会检查辅料和焊料", entry.evidence()));
        continue;
      }
      if (java.util.Set.of(TechnicalDataModuleType.AUXILIARY, TechnicalDataModuleType.SOLDER).contains(type)
          && completeError != null) {
        facts.add(fact(context, type, TechnicalDataAvailability.ERROR, "TECH_BOM_SOURCE_ERROR", completeError, null));
        continue;
      }
      if (type == TechnicalDataModuleType.DRAWING_BOM
          && availability == TechnicalDataAvailability.MISSING) {
        facts.add(checkDrawing(context, reference));
        continue;
      }
      String reason =
          switch (availability) {
            case AVAILABLE -> "本产品 U9 原始 BOM 可用，无需按无 BOM 条件补录";
            case MISSING ->
                type == TechnicalDataModuleType.DRAWING_BOM
                    ? "本产品无 U9 原始 BOM，需要选取并确认电子图库明细"
                    : "本产品无 U9 原始 BOM，需要补录本项资料";
            default -> result == null ? "U9 查询未返回结论，请重新检查" : result.message();
          };
      facts.add(fact(context, type, availability, "U9_ORIGINAL_" + status, reason, reference));
    }
    return availability;
  }

  private com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkContext materialDrawing(
      QuoteBomReadContext context, boolean localGallery) {
    var owner = localGallery ? null : shared.find(TechnicalDataSharedModules.Scope.of(context), "DRAWING_BOM");
    if (!localGallery && (owner == null || owner.versionId() == null
        || !Objects.equals(owner.businessUnit(), context.businessUnitType())
        || !Objects.equals(owner.organization(), context.priceOrgCode()))) return null;
    var drawing = repriceBom.drawing(context, () -> drawingContexts.load(
        owner == null ? context.oaFormItemId() : owner.quoteItemId(), context.businessUnitType(),
        context.priceOrgCode(), owner == null ? context.accountingMonth() : owner.accountingMonth()));
    return drawing != null && drawing.active() && drawing.sourceVersionId() != null ? drawing : null;
  }

  private TechnicalDataSourceFact checkDrawing(QuoteBomReadContext context, String u9Reference) {
    try {
      // 已分派或跨报价共享的技术资料仍走原负责人的提交、确认校验。
      // 图库模块只检查明细是否取得；料号匹配、制造件原料和组树完整性由各自核算检查负责。
      var drawing = repriceBom.drawing(context, () -> drawingContexts.load(context.oaFormItemId(),
          context.businessUnitType(), context.priceOrgCode(), context.accountingMonth()));
      if (drawingReuse.verifiedRevision(drawing)
          || shared.find(TechnicalDataSharedModules.Scope.of(context), "DRAWING_BOM") == null) {
        if (drawing != null && drawing.active() && drawing.sourceVersionId() != null) {
          var savedRows = repriceBom.drawingRows(context);
          boolean hasDetails = savedRows == null
              ? !drawingSources.findByVersionId(drawing.sourceVersionId()).isEmpty() : !savedRows.isEmpty();
          String reference = codec.write(Map.of(
              "sourceVersionId", drawing.sourceVersionId(),
              "workflowStage", Objects.toString(drawing.workflowStage(), ""),
              "compositionFingerprint", Objects.toString(drawing.compositionFingerprint(), "")));
          return fact(context, TechnicalDataModuleType.DRAWING_BOM,
              hasDetails ? TechnicalDataAvailability.AVAILABLE : TechnicalDataAvailability.MISSING,
              hasDetails ? "DRAWING_SOURCE_AVAILABLE" : "DRAWING_SOURCE_PENDING",
              hasDetails ? "已有电子图库明细表，制造件原材料等核算资料单独检查"
                  : "尚无电子图库明细表，当前图库来源版本没有明细",
              reference);
        }
      }
      return fact(context, TechnicalDataModuleType.DRAWING_BOM, TechnicalDataAvailability.MISSING,
          "U9_ORIGINAL_NOT_FOUND", "本产品无 U9 原始 BOM，需要选取并确认电子图库明细", u9Reference);
    } catch (RuntimeException exception) {
      return fact(context, TechnicalDataModuleType.DRAWING_BOM, TechnicalDataAvailability.ERROR,
          "DRAWING_SOURCE_CHECK_FAILED", "图库明细状态查询失败，请核实后重新检查", null);
    }
  }

  private TechnicalDataSourceFact checkManufacturing(
      QuoteBomReadContext context, TechnicalDataAvailability originalBom) {
    if (originalBom == TechnicalDataAvailability.AVAILABLE)
      return fact(
          context,
          TechnicalDataModuleType.MANUFACTURING,
          TechnicalDataAvailability.AVAILABLE,
          "MANUFACTURING_U9_SOURCE",
          "沿用本产品正式 U9 下级关系",
          "U9:" + context.productCode());
    if (originalBom == TechnicalDataAvailability.ERROR)
      return fact(
          context,
          TechnicalDataModuleType.MANUFACTURING,
          TechnicalDataAvailability.ERROR,
          "MANUFACTURING_SOURCE_ERROR",
          "U9 原始来源尚未核实，不能判定缺原材料",
          null);
    try {
      var complete = completeBoms.read(context);
      if (complete != null) return fact(context, TechnicalDataModuleType.MANUFACTURING,
          TechnicalDataAvailability.AVAILABLE, "TECH_BOM_RELATIONS_AVAILABLE", "完整技术BOM已有材料关系，无需图库制造件补录",
          "TECH_BOM:" + complete.version().getId() + ":" + complete.fingerprint());
      var savedRows = repriceBom.drawingRows(context);
      if (savedRows != null) {
        if (savedRows.isEmpty()) return fact(context, TechnicalDataModuleType.MANUFACTURING,
            TechnicalDataAvailability.ERROR, "MANUFACTURING_SAVED_BOM_EMPTY", "已确认的图库 BOM 明细为空，请核实保存版本", null);
        var childrenByParent = savedRows.stream().filter(row -> row.getParentCode() != null)
            .collect(java.util.stream.Collectors.groupingBy(row -> row.getParentCode()));
        var missing = savedRows.stream().filter(row -> "制造件".equals(row.getShapeAttr()))
            .filter(parent -> parent.getPath() == null || parent.getLevel() == null || childrenByParent.getOrDefault(parent.getMaterialCode(), List.of()).stream().noneMatch(child ->
                child.getPath() != null && child.getPath().startsWith(parent.getPath())
                    && Objects.equals(child.getLevel(), parent.getLevel() + 1)
                    && Objects.equals(child.getParentCode(), parent.getMaterialCode())))
            .map(row -> row.getMaterialCode()).distinct().toList();
        return fact(context, TechnicalDataModuleType.MANUFACTURING,
            missing.isEmpty() ? TechnicalDataAvailability.AVAILABLE : TechnicalDataAvailability.MISSING,
            missing.isEmpty() ? "MANUFACTURING_SAVED_BOM_AVAILABLE" : "MANUFACTURING_RAW_MISSING",
            missing.isEmpty() ? "沿用本次已确认 BOM 的制造件下级关系"
                : "已确认 BOM 中制造件缺少下级关系：" + String.join("、", missing),
            "MONTHLY_BOM:" + repriceBom.snapshotId(context));
      }
      var owner = shared.find(TechnicalDataSharedModules.Scope.of(context), "DRAWING_BOM");
      var localDrawing = repriceBom.drawing(context, () -> drawingContexts.load(context.oaFormItemId(),
          context.businessUnitType(), context.priceOrgCode(), context.accountingMonth()));
      boolean verifiedLocal = drawingReuse.verifiedRevision(localDrawing);
      boolean sharedSource = !verifiedLocal && owner != null && (!Objects.equals(owner.quoteItemId(), context.oaFormItemId())
          || !Objects.equals(owner.accountingMonth(), context.accountingMonth()));
      if (sharedSource && (!Objects.equals(owner.organization(), context.priceOrgCode())
          || !Objects.equals(owner.businessUnit(), context.businessUnitType()))) {
        return fact(context, TechnicalDataModuleType.MANUFACTURING, TechnicalDataAvailability.ERROR,
            "MANUFACTURING_SOURCE_SCOPE_MISMATCH", "原图库组织与本报价不一致，请核实来源", null);
      }
      var drawing = verifiedLocal ? localDrawing : repriceBom.drawing(context, () -> drawingContexts.load(
          sharedSource ? owner.quoteItemId() : context.oaFormItemId(), context.businessUnitType(),
          context.priceOrgCode(), sharedSource ? owner.accountingMonth() : context.accountingMonth()));
      if (drawing == null || drawing.sourceVersionId() == null)
        return fact(
            context,
            TechnicalDataModuleType.MANUFACTURING,
            TechnicalDataAvailability.UNCONFIRMED,
            "MANUFACTURING_WAIT_DRAWING",
            "先取得图库明细，再检查制造件原材料关系",
            null);
      var result = manufacturing.inspect(drawing);
      String reference =
          codec.write(
              Map.of(
                  "sourceVersionId",
                  drawing.sourceVersionId(),
                  "fingerprint",
                  result.fingerprint()));
      if (result.nodes().stream().anyMatch(n -> n.state() == TechnicalDataManufacturingSourceQuery.State.RECIPE_NEEDED))
        return fact(context, TechnicalDataModuleType.MANUFACTURING, TechnicalDataAvailability.MISSING,
            "DRAWING_RECIPE_NEEDED", "请确认配方各组分的采购料号和实际用量", reference);
      if (result.nodes().stream().anyMatch(n -> n.state() == TechnicalDataManufacturingSourceQuery.State.SUPPLY_NEEDED))
        return fact(context, TechnicalDataModuleType.MANUFACTURING, TechnicalDataAvailability.MISSING,
            "DRAWING_SUPPLY_NEEDED", "请确认末级图号的供货方式", reference);
      if (result.nodes().stream().anyMatch(n -> n.supplyMode() != null))
        return fact(context, TechnicalDataModuleType.MANUFACTURING, TechnicalDataAvailability.MISSING,
            "DRAWING_SUPPLY_TECHNICAL", "按本产品技术补录的供货方式及用料核算", reference);
      if (result.hasMissing())
        return fact(
            context,
            TechnicalDataModuleType.MANUFACTURING,
            TechnicalDataAvailability.MISSING,
            "MANUFACTURING_RAW_MISSING",
            "存在明确缺少原材料关系的制造件，请按缺失节点补录",
            reference);
      if (result.hasUnresolved()) {
        boolean waitingForFinanceOnly = result.unavailableReason() == null && result.nodes().stream()
            .noneMatch(node -> node.state() == TechnicalDataManufacturingSourceQuery.State.ERROR);
        return fact(
            context,
            TechnicalDataModuleType.MANUFACTURING,
            TechnicalDataAvailability.UNCONFIRMED,
            waitingForFinanceOnly ? MANUFACTURING_WAIT_FINANCE : "MANUFACTURING_WAIT_SOURCE",
            waitingForFinanceOnly ? "仍有图库节点待财务确认 U9 料号，暂不判定为缺原材料"
                : "仍有料号待财务确认或下级查询未成功，暂不判定为缺原材料",
            reference);
      }
      return fact(
          context,
          TechnicalDataModuleType.MANUFACTURING,
          TechnicalDataAvailability.AVAILABLE,
          "MANUFACTURING_SOURCE_AVAILABLE",
          "当前制造件已有下级关系，或本产品没有需要补原料的制造件",
          reference);
    } catch (RuntimeException exception) {
      return fact(
          context,
          TechnicalDataModuleType.MANUFACTURING,
          TechnicalDataAvailability.ERROR,
          "MANUFACTURING_QUERY_FAILED",
          "制造件下级关系检查失败，请核实后重新检查",
          null);
    }
  }

  private TechnicalDataSourceFact checkSalary(QuoteBomReadContext context) {
    try {
      int year = YearMonth.parse(context.accountingMonth()).getYear();
      var match = productMaterials.cmsProduct(context);
      if (match.awaitingChoice()) return TechnicalDataProductMaterialCheck.awaitingCms(context, TechnicalDataModuleType.SALARY);
      String code = match.selected();
      if (code == null) return fact(context, TechnicalDataModuleType.SALARY, TechnicalDataAvailability.MISSING,
          "SALARY_SOURCE_MISSING", "同组织未找到该型号的成品，请补录直接人工工资", null);
      var rows = salary.read(code, year, context.businessUnitType());
      boolean lacksDirect = rows.stream().noneMatch(row -> "SALARY_DIRECT".equals(row.getSourceType()));
      boolean invalid =
          rows.stream()
                  .anyMatch(row -> row.getAmountYuan() == null || row.getAmountYuan().signum() < 0)
              || rows.stream().map(row -> row.getSourceType()).distinct().count() != rows.size();
      String reference =
          codec.write(
              Map.of(
                  "source",
                  "cms_cost_source_effective",
                  "rows",
                  rows.stream()
                      .map(
                          row ->
                              Map.of(
                                  "id",
                                  row.getId(),
                                  "type",
                                  row.getSourceType(),
                                  "amount",
                                  Objects.toString(row.getAmountYuan(), ""),
                                  "period",
                                  Objects.toString(row.getPeriod(), "")))
                      .toList()));
      if (invalid)
        return fact(
            context,
            TechnicalDataModuleType.SALARY,
            TechnicalDataAvailability.ERROR,
            "SALARY_SOURCE_INVALID",
            "工资来源金额异常或同类重复，请财务核实",
            reference);
      if (financeWages != null) {
        var corrected = financeWages.latestCorrection(code, YearMonth.parse(context.accountingMonth()).getYear(),
            context.businessUnitType());
        if (corrected != null && corrected.active()) {
          return fact(context, TechnicalDataModuleType.SALARY, TechnicalDataAvailability.AVAILABLE,
              "SALARY_SOURCE_AVAILABLE", "直接人工工资采用财务临时修正", codec.write(Map.of(
                  "financeDirectWageOverride", corrected, "cms", rows)));
        }
      }
      if (financeWages != null && lacksDirect) {
        var wage = financeWages.find(code, YearMonth.parse(context.accountingMonth()).getYear());
        if (wage != null) {
          return fact(context, TechnicalDataModuleType.SALARY, TechnicalDataAvailability.AVAILABLE,
              "SALARY_SOURCE_AVAILABLE", "直接人工工资采用财务补录", codec.write(Map.of(
                  "financeDirectWage", wage, "cms", rows)));
        }
      }
      if (lacksDirect && !rows.isEmpty()) {
        var blocked = salary.unapprovedHours(code, year, context.businessUnitType());
        if (!blocked.isEmpty()) {
          return fact(context, TechnicalDataModuleType.SALARY, TechnicalDataAvailability.MISSING,
              "SALARY_HOURS_UNAPPROVED", "直接人工缺少生效工资，" + String.join("、", blocked)
                  + " 的 CMS 工时未审批，请技术补录工资并送审",
              codec.write(Map.of("unapprovedHoursPeriods", blocked, "effectiveWages", rows)));
        }
      }
      if (!lacksDirect) {
        return fact(
            context,
            TechnicalDataModuleType.SALARY,
            TechnicalDataAvailability.AVAILABLE,
            "SALARY_SOURCE_AVAILABLE",
            rows.size() == 1 ? "沿用本产品已有单项生效工资" : "沿用本产品已有直接、辅助人工工资",
            reference);
      }
      return fact(
          context,
          TechnicalDataModuleType.SALARY,
          TechnicalDataAvailability.MISSING,
          "SALARY_SOURCE_MISSING",
          rows.isEmpty() ? "本成品没有生效的直接人工工资，请补录并送审" : "已有辅助人员工资，还缺直接人工工资，请补录并送审",
          reference);
    } catch (RuntimeException exception) {
      return fact(
          context,
          TechnicalDataModuleType.SALARY,
          TechnicalDataAvailability.ERROR,
          "SALARY_QUERY_FAILED",
          "工资来源查询失败，请重新检查",
          null);
    }
  }

  private TechnicalDataSourceFact checkNetLoss(QuoteBomReadContext context) {
    try {
      var source =
          netLoss.lookup(
              context.productCode(),
              context.productModel(),
              context.materialOrganizationCode(),
              YearMonth.parse(context.accountingMonth()).getYear(),
              context.businessUnitType());
      return fact(
          context,
          TechnicalDataModuleType.NET_LOSS,
          TechnicalDataAvailability.valueOf(source.status()),
          source.reasonCode(),
          source.message(),
          codec.write(source));
    } catch (RuntimeException exception) {
      return fact(
          context,
          TechnicalDataModuleType.NET_LOSS,
          TechnicalDataAvailability.ERROR,
          "NET_LOSS_QUERY_FAILED",
          "净损失率查询失败，请核实后重查",
          null);
    }
  }

  private TechnicalDataSourceFact fact(
      QuoteBomReadContext context,
      TechnicalDataModuleType type,
      TechnicalDataAvailability availability,
      String code,
      String reason,
      String reference) {
    return new TechnicalDataSourceFact(
        type,
        availability,
        code,
        reason == null || reason.isBlank() ? "来源检查尚未取得有效结论" : reason,
        reference,
        context.scanAt());
  }
}
