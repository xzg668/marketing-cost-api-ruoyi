package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.priceprepare.PricePrepareCalculationResult;
import com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateRequest;
import com.sanhua.marketingcost.service.costing.QuoteItemOem;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionRetryPolicy.Failure;
import com.sanhua.marketingcost.service.pricing.monthly.QuotationPriceSession;
import com.sanhua.marketingcost.service.pricing.monthly.QuotationPriceSessions;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceRequirement;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceRequirementsResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.DrawingSupply;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Manufacturing;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Packaging;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.enums.QuotePriceScenarioType;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.mapper.ElectronicDrawingSourceNodeMapper;
import com.sanhua.marketingcost.mapper.BomCostingRowMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService;
import com.sanhua.marketingcost.service.PackageMaterialMasterQuery;
import com.sanhua.marketingcost.service.PricePrepareScenarioContext;
import com.sanhua.marketingcost.service.PricePrepareService;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 缺价依据来自正式价格准备和当前模块引用；不把整棵 BOM 或辅料直接当成缺价清单。 */
@Service
public class TechnicalDataPriceRequirements {
  private static final Logger log = LoggerFactory.getLogger(TechnicalDataPriceRequirements.class);
  private final PricePrepareService preparation;
  private final MakePartMaterialPriceResolveService prices;
  private final MaterialMasterRawMapper materials;
  private final QuoteTechnicalDataRepository versions;
  private final TechnicalDataTaskRepository tasks;
  private final TechnicalDataVersionContentCodec content;
  private final OaMessageCodec json;
  private final JdbcTemplate jdbc;
  private final TechnicalDataPriceOwnership ownership;
  private final ElectronicDrawingSourceNodeMapper drawingNodes;
  @org.springframework.beans.factory.annotation.Autowired
  private TechnicalDataSpecificationPrices specificationPrices;
  private final BomCostingRowMapper costingRows;
  @org.springframework.beans.factory.annotation.Autowired
  private OemCompressorPricing compressors;
  @org.springframework.beans.factory.annotation.Autowired
  private TechnicalBomContextQuery contexts;
  @org.springframework.beans.factory.annotation.Autowired
  private QuotationPriceSessions sessions;

  public TechnicalDataPriceRequirements(PricePrepareService preparation, MakePartMaterialPriceResolveService prices,
      MaterialMasterRawMapper materials, QuoteTechnicalDataRepository versions, TechnicalDataTaskRepository tasks,
      TechnicalDataVersionContentCodec content, OaMessageCodec json, JdbcTemplate jdbc, TechnicalDataPriceOwnership ownership,
      ElectronicDrawingSourceNodeMapper drawingNodes, BomCostingRowMapper costingRows) {
    this.costingRows = costingRows;
    this.preparation = preparation; this.prices = prices; this.materials = materials; this.versions = versions;
    this.tasks = tasks; this.content = content; this.json = json; this.jdbc = jdbc;
    this.ownership = ownership;
    this.drawingNodes = drawingNodes;
  }

  /** 核算建树前就可能缺整机价。按与正式整机行相同的身份、组织、月份和数量只读查价。 */
  PricePrepareCalculationResult inspectCompressor(QuoteBomReadContext context, OemCompressorPricing.Purchase purchase) {
    var material = purchase.material();
    var scenario = PricePrepareScenarioContext.oaLocked(context.oaFormItemId(), context.priceOrgCode());
    scenario.monthlyPrices().enableInspection();
    var session = sessions.open(new QuotationPriceSessions.Request(context.oaNo(), context.businessUnitType(),
        context.productCode(), context.accountingMonth(), context.scanAt(), scenario.supplierReviews(), scenario.monthlyPrices()));
    var input = new QuotationPriceSession.Input(material.code(), context.priceOrgCode(), material.unit(),
        material.model(), null, null, session.conditions(context.priceOrgCode()), BigDecimal.ONE,
        QuotationPriceSession.Purpose.MATERIAL);
    var result = new PricePrepareCalculationResult();
    result.setInspectedInputs(session.read(List.of(input)));
    result.setSupplierPriceReviews(scenario.supplierReviews().reviews());
    return result;
  }

  PricePrepareCalculationResult inspectCompressor(QuoteBomReadContext context) {
    var purchase = compressors.resolve(context);
    if (purchase == null) throw new IllegalArgumentException("OEM 选择或产品资料已变化，请重新检查");
    return inspectCompressor(context, purchase);
  }

  TechnicalDataPriceRequirementsResponse compressorPrice(QuoteBomReadContext context, Long productId) {
    var purchase = compressors == null ? null : compressors.resolve(context);
    if (purchase == null) return null;
    var material = purchase.material();
    var inspected = inspectCompressor(context, purchase);
    var read = inspected.getInspectedInputs();
    var price = read.values().values().stream().findFirst().orElse(null);
    var problem = read.problems().values().stream().findFirst().orElse(null);
    String code = material.code(), org = context.priceOrgCode(), unit = material.unit();
    String business = context.businessUnitType();
    String specification = code.isBlank() ? material.model() : null;
    String key = json.canonicalHash(specification == null ? List.of(code, org, business, unit, "CNY")
        : List.of("", org, business, unit, "CNY", specification));
    String status = "AVAILABLE";
    String message = "本月已有可用整机价格，无需补录";
    if (price == null) {
      boolean pendingRatio = inspected.getSupplierPriceReviews().stream()
          .anyMatch(review -> Set.of("PENDING", "WAIT_IMPORT").contains(review.status()));
      if (pendingRatio) {
        status = "WAIT_FINANCE_RATIO";
        message = "已有报价，待财务确认供应商比率";
      } else if (problem != null && (problem.reason() == Failure.MISSING
          || problem.reason() == Failure.WAITING && inspectOwnerForProduct(productId, code, specification, org, business, unit) != null)) {
        status = "MISSING";
        message = "OEM 压缩机“" + (code.isBlank() ? specification : code) + "”缺少整机价格，请补录固定不含税单价";
      } else {
        status = "ERROR";
        message = problem == null ? "整机价格查询失败，请重新核实" : problem.message();
      }
    }
    var row = new TechnicalDataPriceRequirement(key, code, material.name(), material.model(), org, unit, "CNY",
        List.of(QuoteItemOem.COMPRESSOR), status, price == null ? null : price.customerPrice(), message, specification);
    return new TechnicalDataPriceRequirementsResponse(List.of(row), "ERROR".equals(status) ? List.of(message) : List.of(),
        json.canonicalHash(Arrays.asList(purchase.fingerprint(), row, price == null ? null : price.selection().fact().evidence().sha256())));
  }

  public TechnicalDataPriceRequirementsResponse check(QuoteTechTask task, QuoteTechProduct product) {
    if (compressors != null && compressors.enabled(product.getOaFormItemId())) {
      var direct = compressorPrice(contexts.read(task, product).context(), product.getId());
      if (direct != null) return direct;
    }
    var modules = tasks.findModules(product.getId());
    String waiting = TechnicalBomPriceReadiness.waiting(modules);
    if (waiting != null) return waiting(product,waiting);
    var failed = modules.stream().filter(module ->
        "PRICE".equals(module.getModuleType()) && "TECHNICAL_BOM_PRICE_FAILED".equals(module.getRequirementReasonCode())).findFirst();
    if (failed.isPresent()) return checkAfterBomFailure(task, product, failed.get().getRequirementReason());
    var demands = new TreeMap<String, Set<String>>();
    List<String> issues = new ArrayList<>();
    // 制造件保存产生的补价先处理已知原料/废料，不以整棵 BOM 完成为前置条件。
    // 核算发现的普通 PRICE 需求仍按正式计价 BOM 检查。
    boolean manufacturingPrices = modules.stream().anyMatch(module ->
        "PRICE".equals(module.getModuleType()) && TechnicalDataManufacturingPrices.ownsRequirement(module));
    boolean composed = modules.stream().anyMatch(module ->
        "PRICE".equals(module.getModuleType()) && isComposedCheck(module));
    if (composed) return checkComposedBom(task, product);
    addModules(product, demands, manufacturingPrices ? Set.of("MANUFACTURING") : Set.of("MANUFACTURING", "SOLDER", "PACKAGE"));
    if (!manufacturingPrices && !addSavedBomDemands(product, demands, issues))
      addPreparedBom(task, product, demands, issues, false);
    return resolveRevisions(task, product, demands, issues, false);
  }

  private TechnicalDataPriceRequirementsResponse waiting(QuoteTechProduct product, String message) {
    return new TechnicalDataPriceRequirementsResponse(List.of(),List.of(message),
        json.canonicalHash(Arrays.asList(product.getId(), product.getRowVersion(), message)));
  }

  /** BOM 未就绪时仍可填写独立保存模块的真实缺价，整产品错误继续保留。 */
  public TechnicalDataPriceRequirementsResponse checkAfterBomFailure(
      QuoteTechTask task, QuoteTechProduct product, String message) {
    if (TechnicalBomPriceReadiness.active(tasks.findModules(product.getId())))
      return waiting(product, Objects.toString(message, "BOM 价格检查失败，请重试"));
    var demands = new TreeMap<String, Set<String>>();
    var savedIssues = new ArrayList<String>();
    addSavedBomDemands(product, demands, savedIssues);
    addModules(product, demands);
    var checked = resolveRevisions(task, product, demands, new ArrayList<>(), false);
    var issues = new LinkedHashSet<>(Arrays.asList(
        Objects.toString(message, "BOM 价格检查失败，请重试").split("；")));
    issues.addAll(checked.issues());
    var combined = List.copyOf(issues);
    return new TechnicalDataPriceRequirementsResponse(checked.items(), combined,
        json.canonicalHash(List.of(checked.fingerprint(), combined)));
  }

  static boolean isComposedCheck(QuoteTechModule module) {
    return Objects.toString(module.getRequirementReasonCode(), "").startsWith("TECHNICAL_BOM_PRICE_");
  }

  public TechnicalDataPriceRequirementsResponse checkComposedBom(QuoteTechTask task, QuoteTechProduct product) {
    var demands = new TreeMap<String, Set<String>>();
    var issues = new ArrayList<String>();
    boolean inspected = addSavedBomDemands(product, demands, issues);
    if (!inspected) addPreparedBom(task, product, demands, issues, true);
    var modules = tasks.findModules(product.getId());
    var supplementalSolder = modules.stream().anyMatch(module ->
        "SOLDER".equals(module.getModuleType()) && Integer.valueOf(1).equals(module.getRequiredFlag())
        && (TechnicalDataGalleryReturnMaterials.MISSING.equals(module.getRequirementReasonCode())
            || TechnicalVacuumPower.BOTH.equals(module.getRequirementReasonCode())
            || TechnicalVacuumPower.RETAINED.equals(module.getRequirementReasonCode())));
    addModules(product, demands, supplementalSolder ? Set.of("PACKAGE", "SOLDER") : Set.of("PACKAGE"));
    return resolveRevisions(task, product, demands, issues, inspected && followsEditedBom(modules));
  }

  static boolean followsEditedBom(List<QuoteTechModule> modules) {
    return TechnicalBomPriceReadiness.active(modules) || modules.stream().anyMatch(module ->
        "MANUFACTURING".equals(module.getModuleType()) && module.getCurrentVersionId() != null);
  }

  private TechnicalDataPriceRequirementsResponse resolveRevisions(QuoteTechTask task, QuoteTechProduct product,
      Map<String, Set<String>> demands, List<String> issues, boolean currentBom) {
    var revisions = ownedRevisions(task, product);
    // 退回后原价归属只决定当前材料能否更正。已经完整核对过用料时，旧材料不能凭归属重新进单。
    if (!currentBom) for (var row : revisions.values()) {
      if (row.materialNo() != null && !row.materialNo().isBlank()) add(demands, row.materialNo(), "SOURCE_REVISION");
    }
    return withPackageSpecifications(task, product, resolve(task, product, demands, issues, revisions.keySet()));
  }

  public TechnicalDataPriceRequirementsResponse previewPackage(QuoteTechTask task, QuoteTechProduct product, List<String> codes) {
    if (codes == null || codes.size() > 500 || codes.stream().anyMatch(code -> code == null || code.isBlank() || code.length() > 64))
      throw new IllegalArgumentException("包装子件料号无效");
    var demands = new TreeMap<String, Set<String>>();
    codes.forEach(code -> add(demands, code, "PACKAGE"));
    return resolve(task, product, demands, new ArrayList<>(), Set.of(), List.of());
  }

  /** 按实际包装用量批量复查手填行。查价只读，不能用手填单价替代系统价或绕过待选供。 */
  List<String> validatePackagePrices(QuoteTechTask task, QuoteTechProduct product, Packaging packaging,
      List<QuoteTechPackageItem> items) {
    if (!"UPLOAD".equals(packaging.entryMode())) return List.of();
    var entered = items.stream().filter(line -> {
      var evidence = content.packageEvidence(line);
      return evidence != null && evidence.confirmedUnitPrice() != null;
    }).toList();
    if (entered.isEmpty()) return List.of();

    String org = task.getApplicableOrgCode();
    var scenario = PricePrepareScenarioContext.oaLocked(product.getOaFormItemId(), org);
    scenario.monthlyPrices().enableInspection();
    var session = sessions.open(new QuotationPriceSessions.Request(task.getOaNo(), task.getBusinessUnitType(), null,
        product.getAccountingMonth(), LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE),
        scenario.supplierReviews(), scenario.monthlyPrices()));
    var inputs = entered.stream().map(line -> new QuotationPriceSession.Input(
        TechnicalDataPackageRules.priceCode(line, content.packageEvidence(line)), org,
        line.getOriginalUnit(), line.getComponentSpec(), null, null, session.conditions(org),
        TechnicalDataPackageRules.perProduct(packaging, line), QuotationPriceSession.Purpose.PACKAGE)).toList();
    var read = session.read(inputs);
    var issues = new ArrayList<String>();
    for (int i = 0; i < inputs.size(); i++) {
      var input = inputs.get(i);
      String label = "第 " + entered.get(i).getLineNo() + " 行 " + input.materialCode();
      if (read.values().containsKey(input)) {
        issues.add(label + " 已有系统价，不能手填。请刷新包装后保存");
        continue;
      }
      var problem = read.problems().get(input);
      if (pendingSupplierChoice(scenario, task, product, input.materialCode())) {
        issues.add(label + " 待选供，不能手填单价");
        continue;
      }
      if (problem.reason() == Failure.MISSING || problem.reason() == Failure.WAITING
          && otherProductOwnsPrice(product.getId(), task.getBusinessUnitType(), input)) continue;
      issues.add(label + " 尚未确认缺价，不能手填。" + problem.message());
    }
    return List.copyOf(issues);
  }

  public TechnicalDataPriceRequirementsResponse checkModuleReferences(QuoteTechTask task, QuoteTechProduct product) {
    var demands = new TreeMap<String, Set<String>>();
    addModules(product, demands);
    return withPackageSpecifications(task,product,resolve(task, product, demands, new ArrayList<>(), Set.of()));
  }

  public TechnicalDataPriceRequirementsResponse checkManufacturingReferences(QuoteTechTask task, QuoteTechProduct product) {
    var demands = new TreeMap<String, Set<String>>();
    addModules(product, demands, Set.of("MANUFACTURING"));
    return resolve(task, product, demands, new ArrayList<>(), Set.of());
  }

  static boolean revisingPrices(QuoteTechProduct product, QuoteTechModule module) {
    return product.getLatestSubmittedVersionId() != null && "PRICE".equals(module.getModuleType())
        && Set.of("RETURNED", "EDITING", "READY").contains(Objects.toString(module.getModuleStatus(), ""));
  }

  /** Reopening an owned source does not make an already adopted quotation price missing. */
  Map<String, com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.PriceItem>
      ownedRevisions(QuoteTechTask task, QuoteTechProduct product) {
    var result = new LinkedHashMap<String, com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.PriceItem>();
    if (product.getLatestSubmittedVersionId() == null) return result;
    var submitted = versions.findVersion(product.getLatestSubmittedVersionId()).orElseThrow();
    if (!Objects.equals(submitted.getProductId(), product.getId())) throw new IllegalStateException("原价格版本不属于本产品");
    var original = content.prices(submitted);
    if (original == null || original.items() == null) return result;
    for (var module : tasks.findModules(product.getId())) {
      if (!revisingPrices(product, module)) continue;
      for (var row : original.items()) {
        Integer owned = jdbc.queryForObject("""
            SELECT COUNT(*) FROM lp_quote_tech_price_claim
            WHERE material_code IN (?,?,?) AND owner_module_id=? AND organization_code=?
              AND business_unit_type=? AND price_unit=? AND currency=?
            """, Integer.class, row.claimKey(task.getBusinessUnitType()),
            com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceIdentity.personal(product.getId(),row.claimKey(task.getBusinessUnitType()),row.organizationCode(),task.getBusinessUnitType(),row.unit(),row.currency()),
            com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceIdentity.effective(row.claimKey(task.getBusinessUnitType()),row.organizationCode(),task.getBusinessUnitType(),row.unit(),row.currency()), module.getId(), row.organizationCode(),
            task.getBusinessUnitType(), row.unit(), row.currency());
        if (owned!=null && owned>0) result.put(row.itemKey(), row);
      }
    }
    return result;
  }

  private void addModules(QuoteTechProduct product, Map<String, Set<String>> demands) {
    addModules(product, demands, Set.of("MANUFACTURING", "SOLDER", "PACKAGE"));
  }

  private void addModules(QuoteTechProduct product, Map<String, Set<String>> demands, Set<String> types) {
    for (var module : tasks.findModules(product.getId())) {
      if (!types.contains(module.getModuleType())) continue;
      Long versionId = module.getCurrentVersionId();
      if (versionId == null) continue;
      var version = versions.findVersion(versionId).orElseThrow();
      if (!Objects.equals(version.getProductId(), product.getId()))
        throw new IllegalStateException("价格依据版本不属于本产品");
      switch (module.getModuleType()) {
        case "MANUFACTURING" -> {
          var value = content.manufacturing(version);
          for (var input : TechnicalDataDrawingPriceInputs.from(value)) add(demands, input.code(), input.role());
          if (value != null && value.supplies() != null) for (var supply : value.supplies()) {
            if (supply.catalogMatched() && !"MANUFACTURE".equals(supply.mode()))
              add(demands, supply.itemNo(), "OUTSOURCE".equals(supply.mode()) ? "OUTSOURCE_PROCESS_FEE" : "DRAWING_PURCHASE");
          }
          if (value != null && value.items() != null) for (var row : value.pricingMaterials()) {
            add(demands, row.rawMaterialNo(), "RAW");
            if (row.evidence() != null && "MATCHED".equals(row.evidence().scrapStatus())) {
                for (var scrap : row.evidence().scrapMappings())
                  add(demands, scrap.materialNo(), "SCRAP");
            }
          }
        }
        case "SOLDER" -> {
          var value = content.solder(version);
          if (value != null && value.items() != null)
            value.items().forEach(row -> add(demands, row.materialNo(), "SOLDER"));
        }
        case "PACKAGE" ->
            versions
                .findPackageItems(versionId)
                .forEach(row -> {
                  var evidence = content.packageEvidence(row);
                  if (evidence == null || !"MANUAL".equals(evidence.kind()))
                    add(demands, TechnicalDataPackageRules.priceCode(row, evidence), "PACKAGE");
                });
        default -> { }
      }
    }
  }

  private TechnicalDataPriceRequirementsResponse resolve(QuoteTechTask task, QuoteTechProduct product, Map<String, Set<String>> demands, List<String> issues, Set<String> revisionKeys) {
    // Recheck saved price demands too. Only the packaging use is covered by a hand-entered package price.
    var declared = new ArrayList<>(applyDrawingScope(task, product, demands));
    if (demands.values().stream().anyMatch(roles -> roles.contains("PACKAGE"))) {
      addPackageModels(task, product, declared, demands, revisionKeys);
    }
    return resolve(task, product, demands, issues, revisionKeys, declared);
  }

  /** 无档案的包装子件也有明确的型号和单位，可直接查价，缺价时按型号生成补价行。 */
  private void addPackageModels(QuoteTechTask task, QuoteTechProduct product,
      List<TechnicalDataDrawingPriceInputs> declared, Map<String, Set<String>> demands, Set<String> revisionKeys) {
    for (var module : tasks.findModules(product.getId())) {
      if (!"PACKAGE".equals(module.getModuleType()) || module.getCurrentVersionId() == null) continue;
      var version = versions.findVersion(module.getCurrentVersionId()).orElseThrow();
      if (!Objects.equals(version.getProductId(), product.getId())) throw new IllegalStateException("包装版本不属于本产品");
      var entered = new HashSet<String>();
      var replacedRevisions = new HashSet<String>();
      var automatic = new HashSet<String>();
      for (var line : versions.findPackageItems(version.getId())) {
        var evidence = content.packageEvidence(line);
        String code = TechnicalDataPackageRules.priceCode(line, evidence);
        if (evidence != null && evidence.confirmedUnitPrice() != null) {
          entered.add(code);
          if (revisionKeys.contains(priceKey(task, code, line.getOriginalUnit()))) replacedRevisions.add(code);
          continue;
        }
        automatic.add(code);
        if (!TechnicalDataPackageRules.declaredCode(line, evidence)) continue;
        declared.add(new TechnicalDataDrawingPriceInputs(code, line.getComponentName(),
            line.getComponentSpec(), line.getOriginalUnit(),
            com.sanhua.marketingcost.service.pricing.monthly.QuotationPriceSession.Purpose.PACKAGE, "PACKAGE"));
      }
      entered.removeAll(automatic);
      entered.forEach(code -> demands.computeIfPresent(code, (key, roles) -> {
        roles.remove("PACKAGE");
        // 退回会重新开放原补价。只有本次包装已覆盖同一价格，且没有其他用途时才撤销该项。
        if (replacedRevisions.contains(code) && roles.equals(Set.of("SOURCE_REVISION"))) return null;
        return roles.isEmpty() ? null : roles;
      }));
    }
  }

  private List<TechnicalDataDrawingPriceInputs> applyDrawingScope(QuoteTechTask task, QuoteTechProduct product,
      Map<String, Set<String>> demands) {
    var modules = tasks.findModules(product.getId());
    boolean completeBom = TechnicalBomPriceReadiness.active(modules);
    String type = completeBom ? "DRAWING_BOM" : "MANUFACTURING";
    return modules.stream().filter(module -> type.equals(module.getModuleType()))
        .map(QuoteTechModule::getCurrentVersionId).filter(Objects::nonNull).findFirst().map(id -> {
          var version = versions.findVersion(id).orElseThrow();
          if (!Objects.equals(product.getId(), version.getProductId())) throw new IllegalStateException("制造件价格依据不属于本产品");
          if (completeBom || content.technicalBom(version) != null)
            return TechnicalDataDrawingPriceInputs.fromVersion(content, version);
          var saved = content.manufacturing(version);
          return TechnicalDataDrawingPriceInputs.from(activeSupplies(task, product, saved, demands));
        }).orElse(List.of());
  }

  // 制造件快照及上次检查的补价清单都可能早于报价员删除。按来源行排除，保留同料号其他用处。
  private Manufacturing activeSupplies(QuoteTechTask task, QuoteTechProduct product, Manufacturing saved,
      Map<String, Set<String>> demands) {
    if (saved == null || saved.evidence() == null || saved.evidence().drawingSourceVersionId() == null
        || saved.supplies().stream().noneMatch(row -> "PURCHASE".equals(row.mode()))) return saved;
    var removed = drawingNodes.removedPurchaseNodes(product.getOaFormItemId(), task.getOaNo(),
        product.getAccountingMonth(), task.getApplicableOrgCode(), saved.evidence().drawingSourceVersionId());
    // 已发布的旧图库可能仍写着按件补录。逐行核对本次有效 BOM，其他位置的同图号仍须补价。
    var adopted = saved.supplies().stream().anyMatch(r -> !r.catalogMatched() && "PURCHASE".equals(r.mode()))
        ? costingRows.currentDrawingPurchases(task.getOaNo(), product.getOaFormItemId(),
            product.getAccountingMonth(), task.getApplicableOrgCode()) : List.<BomCostingRowMapper.DrawingPurchase>of();
    if (removed.isEmpty() && adopted.isEmpty()) return saved;
    var visible = new ArrayList<DrawingSupply>();
    var deletedCodes = new HashSet<String>();
    var keptCodes = new HashSet<String>();
    for (var row : saved.supplies()) {
      if ("PURCHASE".equals(row.mode())) {
        String number = row.itemNo() == null || row.itemNo().isBlank() ? row.drawingNo() : row.itemNo();
        String code = row.catalogMatched() ? number.trim() : ElectronicDrawingSupplyMode.costingCode(row.mode(), number);
        if (row.sourceNodeId() != null && (removed.contains(row.sourceNodeId())
            || adopted.stream().anyMatch(used -> row.sourceNodeId().equals(used.sourceNodeId())
                && code.equals(used.declaredCode()) && used.materialCode() != null
                && com.sanhua.marketingcost.service.electronicdrawing.DrawingPurchaseUsage.unit(used.unit()) != null
                && !ElectronicDrawingSupplyMode.isPriceCode(used.materialCode())))) {
          deletedCodes.add(code);
          continue;
        }
        keptCodes.add(code);
      }
      visible.add(row);
    }
    deletedCodes.removeAll(keptCodes);
    for (String code : deletedCodes) {
      var roles = demands.get(code);
      if (roles != null && roles.remove("DRAWING_PURCHASE") && roles.isEmpty()) demands.remove(code);
    }
    return new Manufacturing(saved.items(), saved.evidence(), visible, saved.makePartUsages());
  }

  private String priceKey(QuoteTechTask task, String code, String unit) {
    return json.canonicalHash(List.of(code, task.getApplicableOrgCode(), task.getBusinessUnitType(), unit, "CNY"));
  }

  private TechnicalDataPriceRequirementsResponse resolve(QuoteTechTask task, QuoteTechProduct product,
      Map<String, Set<String>> demands, List<String> issues, Set<String> revisionKeys,
      List<TechnicalDataDrawingPriceInputs> drawingInputs) {
    var now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    var scenario = PricePrepareScenarioContext.oaLocked(product.getOaFormItemId(), task.getApplicableOrgCode());
    List<TechnicalDataPriceRequirement> result = new ArrayList<>();
    List<Object> sharedEvidence = new ArrayList<>();
    var organization = MaterialOrganization.fromPriceOrgCode(task.getApplicableOrgCode());
    for (var demand : demands.entrySet()) {
      String code = demand.getKey();
      var declared = drawingInputs.stream().filter(row -> code.equals(row.code())).toList();
      if (declared.stream().map(row -> Arrays.asList(row.unit(), row.purpose(), "PACKAGE".equals(row.role()) ? null : row.specification())).distinct().count() > 1) {
        issues.add(code + (demand.getValue().contains("PACKAGE") ? " 的包装计价单位或用途不一致，请核对" : " 的图库补录计价单位、规格或用途不一致，请核对"));
        continue;
      }
      var drawing = declared.isEmpty() ? null : declared.getFirst();
      var masters = drawing != null && "PACKAGE".equals(drawing.role())
          ? List.<MaterialMasterRaw>of() : priceMaterials(code, organization, demand.getValue());
      if (masters.size() > 1 || drawing == null && (masters.isEmpty() || masters.getFirst().getUnit() == null
          || masters.getFirst().getUnit().isBlank())) {
        issues.add(code + " 的组织或采购单位尚未核实，请先核对料品档案");
        continue;
      }
      var master = masters.isEmpty() ? null : masters.getFirst();
      String unit = drawing == null ? master.getUnit().trim() : drawing.unit();
      String key = priceKey(task, code, unit);
      String status, message;
      BigDecimal price = null;
      boolean waiting = false;
      try {
        var resolved = drawing != null ? prices.calculateDrawingUnitPrice(code,
            drawing.unit(), drawing.specification(), product.getAccountingMonth(), now, task.getOaNo(), task.getBusinessUnitType(),
            scenario, MakePartMaterialPriceResolveService.Purpose.valueOf(drawing.purpose().name())) :
            prices.calculateMaterialUnitPrice(
                code,
                product.getAccountingMonth(),
                now.toLocalDate(),
                now,
                task.getOaNo(),
                task.getBusinessUnitType(),
                scenario,
                materialPurpose(demand.getValue()));
        if (resolved == null) throw new IllegalStateException("取价未返回结果");
        price = resolved.getUnitPrice();
        waiting = "WAITING".equals(resolved.getFailureReason());
        if ("OK".equals(resolved.getStatus()) && price != null && price.signum() > 0) {
          status = "AVAILABLE";
        } else if (waiting && pendingSupplierChoice(scenario, task, product, code)) {
          // 仅带有本行选供依据的等待交给核算员，不能将待审批或查询异常当作缺比率。
          status = "WAIT_FINANCE_RATIO";
        } else if ("OUTSOURCE_FEE_CONFIRMATION_REQUIRED".equals(resolved.getFailureReason())) {
          status = "WAIT_FINANCE_SOURCE";
        } else if (price == null && "MISSING_PRICE".equals(resolved.getStatus())) {
          status = "MISSING";
        } else {
          status = "ERROR";
        }
        message = resolved.getRemark();
      } catch (RuntimeException exception) {
        log.warn(
            "technical price requirement failed: task={} product={} material={}",
            task.getId(),
            product.getId(),
            code,
            exception);
        status = "ERROR"; message = "取价检查失败，请重试";
      }
      if (!Set.of("ERROR", "WAIT_FINANCE_SOURCE", "WAIT_FINANCE_RATIO").contains(status) && revisionKeys.contains(key)) {
        status = "REVISION";
        message = demand.getValue().contains("PACKAGE")
            ? "本单包装固定价确认生效后，将替换本月原补录价"
            : "修改原补录来源；已采用的月价保持不变";
      }
      if ("MISSING".equals(status) || waiting && !"WAIT_FINANCE_RATIO".equals(status)) {
        var inspectedOwner=inspectOwnerForProduct(product.getId(),code,null,task.getApplicableOrgCode(),task.getBusinessUnitType(),unit);
        if(inspectedOwner!=null) {
          var owner=inspectedOwner.owner();
          var original=inspectedOwner.version();
          var entry=inspectedOwner.entry();
          if (!Objects.equals(owner.productId(), product.getId())) {
            status = "MISSING";
            price = null;
            message = "尚无适用的生效价，本单可独立补价";
          } else if (waiting && entry != null && "DRAFT".equals(original.getVersionStatus())
              && tasks.findModules(product.getId()).stream().anyMatch(module ->
                  Objects.equals(module.getId(), owner.moduleId()) && "PRICE".equals(module.getModuleType())
                      && Objects.equals(module.getCurrentVersionId(), owner.versionId())
                      && "TECHNICAL_BOM_PRICE_FAILED".equals(module.getRequirementReasonCode())
                      && Set.of("PENDING", "EDITING", "READY", "RETURNED").contains(Objects.toString(module.getModuleStatus(), "")))) {
            // 检查异常会临时撤下 required 标记；重试时恢复本人的可编辑草稿需求，不能把草稿当作已生效价格。
            status = "MISSING";
            price = null;
            message = "继续使用已保存的补录资料，提交后生效";
          }
        }
      }
      String specification = drawing == null ? null : drawing.specification();
      result.add(new TechnicalDataPriceRequirement(key, code, drawing == null ? master.getMaterialName() : drawing.name(),
          drawing == null ? master.getMaterialModel() : specification, task.getApplicableOrgCode(),
          unit, "CNY", List.copyOf(demand.getValue()), status, price, message, specification));
      if ("ERROR".equals(status)) issues.add(code + "：" + message);
    }
    return new TechnicalDataPriceRequirementsResponse(List.copyOf(result), List.copyOf(issues), json.canonicalHash(List.of(result, issues, sharedEvidence)));
  }

  private static MakePartMaterialPriceResolveService.Purpose materialPurpose(Set<String> roles) {
    if (roles.contains("OUTSOURCE_PROCESS_FEE")) return MakePartMaterialPriceResolveService.Purpose.OUTSOURCE_PROCESS_FEE;
    if (roles.contains("SCRAP")) return MakePartMaterialPriceResolveService.Purpose.SCRAP;
    if (roles.contains("PACKAGE")) return MakePartMaterialPriceResolveService.Purpose.PACKAGE;
    if (roles.equals(Set.of("SOLDER"))) return MakePartMaterialPriceResolveService.Purpose.SUPPLEMENTAL_SOLDER;
    return MakePartMaterialPriceResolveService.Purpose.MATERIAL;
  }

  private static boolean pendingSupplierChoice(PricePrepareScenarioContext scenario, QuoteTechTask task,
      QuoteTechProduct product, String code) {
    return scenario.supplierReviews().reviews().stream().anyMatch(review -> {
      var scope = review.scope();
      return ("PENDING".equals(review.status()) || "WAIT_IMPORT".equals(review.status()))
          && Objects.equals(code, scope.materialCode())
          && Objects.equals(task.getApplicableOrgCode(), scope.orgCode())
          && Objects.equals(product.getOaFormItemId(), scope.oaFormItemId())
          && Objects.equals(product.getAccountingMonth(), scope.periodMonth())
          && Objects.equals(task.getOaNo(), scope.oaNo())
          && Objects.equals(task.getBusinessUnitType(), scope.businessUnitType());
    });
  }

  private List<MaterialMasterRaw> priceMaterials(String code, MaterialOrganization organization, Set<String> roles) {
    if (roles.contains("PACKAGE")) return PackageMaterialMasterQuery.findExact(materials, code, organization);
    return materials.selectByLatestBatchAndCodes(List.of(code), null, organization.getCode());
  }


  private TechnicalDataPriceRequirementsResponse withPackageSpecifications(QuoteTechTask task,QuoteTechProduct product,
      TechnicalDataPriceRequirementsResponse original) {
    var module=tasks.findModules(product.getId()).stream().filter(row->"PACKAGE".equals(row.getModuleType())).findFirst().orElse(null);
    if(module==null || module.getCurrentVersionId()==null) return original;
    var version=versions.findVersion(module.getCurrentVersionId()).orElseThrow();
    if(!Objects.equals(version.getProductId(),product.getId())) throw new IllegalStateException("包装版本不属于本产品");
    var packaging=content.packaging(version);
    var lines=versions.findPackageItems(version.getId()).stream().filter(row->{var evidence=content.packageEvidence(row);return evidence!=null && "MANUAL".equals(evidence.kind());}).toList();
    if(lines.isEmpty()) return original;
    var masters=materials.selectByLatestBatchAndCodes(lines.stream().map(QuoteTechPackageItem::getComponentMaterialNo).distinct().toList(),null,
        MaterialOrganization.fromPriceOrgCode(task.getApplicableOrgCode()).getCode()).stream().collect(java.util.stream.Collectors.toMap(MaterialMasterRaw::getMaterialCode,
            java.util.function.Function.identity(),(a,b)->{throw new IllegalArgumentException("当前组织存在重复料品档案："+a.getMaterialCode());}));
    var identities=new LinkedHashMap<QuoteTechPackageItem,TechnicalBomContributions.PackagePricingIdentity>();
    var coded=new TreeMap<String,Set<String>>();
    for(var line:lines) {
      var identity=TechnicalBomContributions.packagePricingIdentity(line.getComponentMaterialNo(),line.getComponentSpec(),line.getOriginalUnit(),masters.get(line.getComponentMaterialNo()));
      if(identity.specificationOnly()) identities.put(line,identity);else add(coded,identity.materialCode(),"PACKAGE");
    }
    var codedResult=resolve(task,product,coded,new ArrayList<>(),Set.of());
    var requests=identities.entrySet().stream().map(row->new TechnicalDataSpecificationPrices.Input(row.getValue().specification(),row.getValue().unit(),
        TechnicalDataPackageRules.perProduct(packaging,row.getKey()))).toList();
    var read=requests.isEmpty()?new com.sanhua.marketingcost.service.pricing.monthly.QuotationPriceSession.Read(Map.of(),Map.of()):specificationPrices.read(task,product,requests);
    var result=new LinkedHashMap<String,TechnicalDataPriceRequirement>();original.items().forEach(row->result.put(row.itemKey(),row));codedResult.items().forEach(row->result.put(row.itemKey(),row));
    var issues=new ArrayList<>(original.issues());issues.addAll(codedResult.issues());var evidence=new ArrayList<Object>();
    var revisions=ownedRevisions(task,product);
    for(var line:identities.keySet()) {
      var identity=identities.get(line);
      var input=java.util.stream.Stream.concat(read.values().keySet().stream(),read.problems().keySet().stream()).filter(row->
          Objects.equals(row.specification(),identity.specification()) && Objects.equals(row.unit(),identity.unit())
          && Objects.equals(row.basisQuantity(),TechnicalDataPackageRules.perProduct(packaging,line))).findFirst().orElseThrow();
      String key=json.canonicalHash(List.of("",task.getApplicableOrgCode(),task.getBusinessUnitType(),input.unit(),"CNY",input.specification()));
      var price=read.values().get(input);var problem=read.problems().get(input);
      String status=price!=null?"AVAILABLE":problem.reason()==com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionRetryPolicy.Failure.MISSING?"MISSING":"ERROR";
      String message=price==null?problem.message():"已有适用价格，无需补录";
      var owner=inspectOwnerForProduct(product.getId(),"",input.specification(),task.getApplicableOrgCode(),task.getBusinessUnitType(),input.unit());
      if(owner!=null && price==null && Set.of(com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionRetryPolicy.Failure.MISSING,com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionRetryPolicy.Failure.WAITING).contains(problem.reason())) {
        if(Objects.equals(owner.owner().productId(),product.getId())) status="MISSING";
        else { status="MISSING"; message="尚无适用的生效价，本单可独立补价"; }
        if(Objects.equals(owner.owner().productId(),product.getId())) evidence.add(Arrays.asList(owner.owner(),owner.entry()));
      }
      if(!"ERROR".equals(status) && revisions.containsKey(key)) status="REVISION";
      result.put(key,new TechnicalDataPriceRequirement(key,"",line.getComponentName(),content.packageEvidence(line).model(),task.getApplicableOrgCode(),
          input.unit(),"CNY",List.of("PACKAGE"),status,price==null?null:price.customerPrice(),message,input.specification()));
      if("ERROR".equals(status)) issues.add(input.specification()+"："+message);
    }
    var items=List.copyOf(result.values());return new TechnicalDataPriceRequirementsResponse(items,List.copyOf(issues),json.canonicalHash(List.of(original.fingerprint(),items,issues,evidence)));
  }

  record OwnerInput(com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceOwner owner,
      com.sanhua.marketingcost.entity.QuoteTechDataVersion version,
      com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.PriceItem entry) {}

  /** The same full ownership scope is used by saved requirements and current input inspection. */
  OwnerInput inspectOwner(String code,String organization,String businessUnit,String unit) {
    return inspectOwner(code,null,organization,businessUnit,unit);
  }
  OwnerInput inspectOwner(String code,String specification,String organization,String businessUnit,String unit) {
    return inspectOwnerForProduct(null,code,specification,organization,businessUnit,unit);
  }
  /** 其他报价尚未生效的补价不占用本产品，允许在本单独立补填。 */
  boolean otherProductOwnsPrice(Long productId, String businessUnit, QuotationPriceSession.Input input) {
    var owner = inspectOwnerForProduct(productId, input.materialCode(), input.specification(),
        input.organization(), businessUnit, input.unit());
    return owner != null && !Objects.equals(owner.owner().productId(), productId);
  }

  OwnerInput inspectOwnerForProduct(Long product,String code,String specification,String organization,String businessUnit,String unit) {
    var key=com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceIdentity.claim(code,specification,organization,businessUnit,unit,"CNY");
    var owner=product==null?null:ownership.find(com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceIdentity.personal(product,key,organization,businessUnit,unit,"CNY"));
    if(owner==null) owner=ownership.source(key,organization,businessUnit,unit,"CNY");
    if(owner==null || "CANCELLED".equals(owner.taskStatus())
        || !Objects.equals(owner.organizationCode(),organization) || !Objects.equals(owner.businessUnit(),businessUnit)
        || !Objects.equals(owner.unit(),unit) || !"CNY".equals(owner.currency())) return null;
    var original=owner.versionId()==null?null:versions.findVersion(owner.versionId()).orElse(null);
    var saved=original==null || !Objects.equals(original.getProductId(),owner.productId())?null:content.prices(original);
    var entry=saved==null || saved.items()==null?null:saved.items().stream().filter(row->key.equals(row.claimKey(businessUnit))
        && organization.equals(row.organizationCode()) && unit.equals(row.unit()) && "CNY".equals(row.currency())).findFirst().orElse(null);
    return new OwnerInput(owner,original,entry);
  }

  /** Retain known demands when a later BOM/source query fails; never create a formal BOM here. */
  private boolean addSavedBomDemands(QuoteTechProduct product, Map<String, Set<String>> demands, List<String> issues) {
    // A technical price check records only its actual demands on the existing module.
    // Re-resolve their prices here; final submission separately rechecks the current BOM.
    var module = tasks.findModules(product.getId()).stream().filter(row -> "PRICE".equals(row.getModuleType())).findFirst().orElse(null);
    if (module != null && module.getSourceReference() != null && module.getSourceReference().startsWith("{")) {
      var evidence = json.read(module.getSourceReference());
      if ("CURRENT_BOM_PRICE_DEMANDS".equals(evidence.path("kind").asText())) {
        for (var row : evidence.path("items")) {
          String code = row.path("materialNo").asText();
          if (!code.isBlank()) {
            if (row.path("roles").isEmpty()) add(demands, code, "BOM");
            else row.path("roles").forEach(role -> add(demands, code, role.asText()));
          }
        }
        evidence.path("issues").forEach(issue -> issues.add(issue.asText()));
        return true;
      }
    }
    return false;
  }

  private void addPreparedBom(QuoteTechTask task, QuoteTechProduct product, Map<String, Set<String>> demands,
      List<String> issues, boolean requireCompleteBasis) {
    var batches =
        jdbc.queryForList(
            "SELECT current_bom_build_batch_id,product_code FROM lp_quote_costing_workspace WHERE"
                + " oa_form_item_id=? AND period_month=?",
            product.getOaFormItemId(),
            product.getAccountingMonth());
    if (batches.isEmpty() || batches.getFirst().get("current_bom_build_batch_id") == null) {
      issues.add("请先完成本产品 BOM 及计价对象检查");
      return;
    }
    var request = new PricePrepareGenerateRequest();
    request.setOaNo(task.getOaNo()); request.setOaFormItemId(product.getOaFormItemId());
    String costingCode = product.getMaterialNo();
    if (costingCode == null || costingCode.isBlank()) {
      costingCode = Objects.toString(batches.getFirst().get("product_code"), null);
    }
    if (costingCode == null || costingCode.isBlank()) {
      issues.add("本产品缺少已准备的核算身份，请重新检查BOM");
      return;
    }
    request.setTopProductCode(costingCode); request.setTopProductCodes(List.of(costingCode));
    request.setPeriodMonth(product.getAccountingMonth()); request.setBusinessUnitType(task.getBusinessUnitType());
    request.setScenarioType(QuotePriceScenarioType.OA_LOCKED);
    try {
      var prepared = preparation.calculateForTechnical(request);
      if (prepared == null || prepared.getSummary() == null || "FAILED".equals(prepared.getSummary().getStatus())) {
        issues.add("BOM 价格检查失败，请核对后重新检查"); return;
      }
      if (prepared.getItems().isEmpty() && prepared.getGaps().isEmpty()) {
        issues.add("尚未生成实际计价物料，不能判定价格已齐全"); return;
      }
      var otherIssues = new ArrayList<String>();
      for (var gap : technicalGaps(prepared)) {
        // 制造件汇总把基础料件的待审批价格包装为来源异常；按该基础料件重新核对已填资料。
        // resolve 仍区分 WAITING、真实来源错误和冲突，不把草稿用于正式成本计算。
        boolean manufacturingPrice = requireCompleteBasis && "PRICE_SOURCE_ERROR".equals(gap.getGapType())
            && Set.of("RAW_PRICE_ERROR", "SCRAP_PRICE_ERROR").contains(Objects.toString(gap.getReasonCode(), ""));
        if (!missingPriceGap(gap) && !manufacturingPrice) {
          otherIssues.add(Objects.toString(gap.getMessage(), "尚有结构或价格来源问题"));
        } else {
          add(demands, gap.getGapMaterialCode(),
              Set.of("MISSING_SCRAP_PRICE", "SCRAP_PRICE_ERROR").contains(Objects.toString(gap.getReasonCode(), "")) ? "SCRAP" : "BOM");
        }
      }
      // 普通补价只办理确定的缺价物料；其他来源问题继续在核算检查中阻断。
      // 组树后的完整检查仍要求全部依据可用，不能将未核实来源当作已补齐。
      if (requireCompleteBasis || demands.isEmpty()) issues.addAll(otherIssues);
    } catch (RuntimeException exception) {
      log.warn("technical BOM price requirements failed: product={}", product.getId(), exception);
      issues.add("BOM 价格检查失败，请重试");
    }
  }

  static List<PricePrepareGap> technicalGaps(
      com.sanhua.marketingcost.dto.priceprepare.PricePrepareCalculationResult prepared) {
    // Supplier review remains in the finance pricing workflow; it is not a missing price
    // for the technician to enter and must not prevent dispatching other missing materials.
    var reviews = prepared.getSupplierPriceReviews();
    return prepared.getGaps().stream().filter(gap -> !financeScrapMapping(gap))
        .filter(gap -> !"SPECIAL_PRICE_REQUIRED".equals(gap.getReasonCode())
            && !"OUTSOURCE_FEE_CONFIRMATION_REQUIRED".equals(gap.getReasonCode())).filter(gap -> !(("MISSING_PRICE".equals(gap.getGapType())
        && "WAITING".equals(gap.getReasonCode()) || "PRICE_SOURCE_ERROR".equals(gap.getGapType())
        && Set.of("RAW_PRICE_ERROR", "SCRAP_PRICE_ERROR").contains(Objects.toString(gap.getReasonCode(), "")))
        && reviews != null && reviews.stream().anyMatch(review ->
            Set.of("PENDING", "WAIT_IMPORT").contains(review.status())
                && Objects.equals(gap.getGapMaterialCode(), review.scope().materialCode())))).toList();
  }

  static boolean financeScrapMapping(PricePrepareGap gap) {
    return "MISSING_STRUCTURE".equals(gap.getGapType()) && "lp_material_scrap_ref".equals(gap.getSourceTable())
        || "MISSING_SCRAP_MAPPING".equals(gap.getGapType());
  }

  static boolean missingPriceGap(PricePrepareGap gap) {
    return "MISSING_PRICE".equals(gap.getGapType())
        && !Objects.toString(gap.getReasonCode(), "").contains("CONFLICT")
        && gap.getGapMaterialCode() != null && !gap.getGapMaterialCode().isBlank();
  }

  static boolean confirmedMissingPriceGap(PricePrepareGap gap) {
    return missingPriceGap(gap) && Set.of("", "MISSING", "MISSING_PRICE", "MISSING_RAW_PRICE", "MISSING_SCRAP_PRICE")
        .contains(Objects.toString(gap.getReasonCode(), ""));
  }

  private static void add(Map<String, Set<String>> demands, String code, String role) {
    if (code == null || code.isBlank()) throw new IllegalStateException("价格依据缺少真实料号");
    demands.computeIfAbsent(code.trim(), ignored -> new TreeSet<>()).add(role);
  }
}
