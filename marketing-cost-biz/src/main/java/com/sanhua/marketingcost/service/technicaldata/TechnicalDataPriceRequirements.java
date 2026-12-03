package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateRequest;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceRequirement;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceRequirementsResponse;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.enums.QuotePriceScenarioType;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService;
import com.sanhua.marketingcost.service.PackageMaterialMasterQuery;
import com.sanhua.marketingcost.service.PricePrepareScenarioContext;
import com.sanhua.marketingcost.service.PricePrepareService;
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
  @org.springframework.beans.factory.annotation.Autowired
  private TechnicalDataSpecificationPrices specificationPrices;

  public TechnicalDataPriceRequirements(PricePrepareService preparation, MakePartMaterialPriceResolveService prices,
      MaterialMasterRawMapper materials, QuoteTechnicalDataRepository versions, TechnicalDataTaskRepository tasks,
      TechnicalDataVersionContentCodec content, OaMessageCodec json, JdbcTemplate jdbc, TechnicalDataPriceOwnership ownership) {
    this.preparation = preparation; this.prices = prices; this.materials = materials; this.versions = versions;
    this.tasks = tasks; this.content = content; this.json = json; this.jdbc = jdbc;
    this.ownership = ownership;
  }

  public TechnicalDataPriceRequirementsResponse check(QuoteTechTask task, QuoteTechProduct product) {
    var modules = tasks.findModules(product.getId());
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
    if (!manufacturingPrices) addBom(task, product, demands, issues, composed);
    var revisions = ownedRevisions(task, product);
    revisions.values().forEach(row -> { if(row.materialNo()!=null && !row.materialNo().isBlank()) add(demands, row.materialNo(), "SOURCE_REVISION"); });
    return withPackageSpecifications(task,product,resolve(task, product, demands, issues, revisions.keySet()));
  }

  /** BOM 未就绪时仍可填写独立保存模块的真实缺价，整产品错误继续保留。 */
  public TechnicalDataPriceRequirementsResponse checkAfterBomFailure(
      QuoteTechTask task, QuoteTechProduct product, String message) {
    var demands = new TreeMap<String, Set<String>>();
    var savedIssues = new ArrayList<String>();
    addSavedBomDemands(product, demands, savedIssues);
    addModules(product, demands);
    var revisions = ownedRevisions(task, product);
    revisions.values().forEach(row -> { if(row.materialNo()!=null && !row.materialNo().isBlank()) add(demands, row.materialNo(), "SOURCE_REVISION"); });
    var checked = withPackageSpecifications(task,product,resolve(task, product, demands, new ArrayList<>(), revisions.keySet()));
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
    addBom(task, product, demands, issues, true);
    addModules(product, demands, Set.of("PACKAGE"));
    var revisions = ownedRevisions(task, product);
    revisions.values().forEach(row -> { if(row.materialNo()!=null && !row.materialNo().isBlank()) add(demands, row.materialNo(), "SOURCE_REVISION"); });
    return withPackageSpecifications(task,product,resolve(task, product, demands, issues, revisions.keySet()));
  }

  public TechnicalDataPriceRequirementsResponse previewPackage(QuoteTechTask task, QuoteTechProduct product, List<String> codes) {
    if (codes == null || codes.size() > 500 || codes.stream().anyMatch(code -> code == null || code.isBlank() || code.length() > 64))
      throw new IllegalArgumentException("包装子件料号无效");
    var demands = new TreeMap<String, Set<String>>();
    codes.forEach(code -> add(demands, code, "PACKAGE"));
    return resolve(task, product, demands, new ArrayList<>(), Set.of(), List.of());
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

  /** 列表使用已检查的需求和当前保存资料，不为刷新页面重新执行价格准备。 */
  public com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSharedModuleInfo savedSharedSource(
      Long itemId, String month, String businessUnit, String organization) {
    var snapshots = jdbc.queryForList("SELECT technical_check_json FROM lp_quote_costing_workspace WHERE oa_form_item_id=? AND period_month=?",
        String.class, itemId, month);
    if (snapshots.isEmpty() || snapshots.getFirst() == null) return null;
    var evidence = json.read(snapshots.getFirst()).path("evidence");
    var demands = new TreeMap<String, Set<String>>();
    for (var gap : evidence.path("PRICE").path("gaps")) {
      if (gap.size() < 3 || !"MISSING_PRICE".equals(gap.path(1).asText()) || gap.path(2).asText().contains("CONFLICT")) continue;
      add(demands, gap.path(0).asText(), "BOM");
    }
    var product = versions.findActiveProduct(itemId, month).orElse(null);
    if (product != null) addModules(product, demands);
    if (demands.isEmpty()) return null;
    var owners = new ArrayList<com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceOwner>();
    var sourceEvidence = new ArrayList<Object>();
    for (var demand : demands.entrySet()) {
      String code = demand.getKey();
      var owner = ownership.find(code);
      if (owner == null || owner.versionId() == null || "CANCELLED".equals(owner.taskStatus())
          || product != null && Objects.equals(product.getId(), owner.productId())
          || !Objects.equals(owner.businessUnit(), businessUnit) || !Objects.equals(owner.organizationCode(), organization)
          || !"CNY".equals(owner.currency())) return null;
      var masters = priceMaterials(code, MaterialOrganization.fromPriceOrgCode(organization), demand.getValue());
      if (masters.size() != 1 || !Objects.equals(masters.getFirst().getUnit(), owner.unit())) return null;
      var version = versions.findVersion(owner.versionId()).orElse(null);
      var saved = version == null || !Objects.equals(version.getProductId(), owner.productId()) ? null : content.prices(version);
      var row = saved == null || saved.items() == null ? null : saved.items().stream().filter(value ->
          code.equals(value.materialNo()) && organization.equals(value.organizationCode())
              && owner.unit().equals(value.unit()) && "CNY".equals(value.currency())).findFirst().orElse(null);
      if (row == null || !TechnicalDataPriceRules.validate(row).isEmpty()) return null;
      owners.add(owner); sourceEvidence.add(List.of(owner, row));
    }
    var first = owners.getFirst();
    boolean oneSource = owners.stream().allMatch(owner -> Objects.equals(owner.taskId(), first.taskId()));
    boolean submitted = owners.stream().allMatch(owner -> TechnicalDataSubmissionState.submitted(owner.moduleStatus()));
    return new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSharedModuleInfo("PRICE", submitted ? "SUBMITTED" : "SAVED",
        oneSource ? first.taskId() : null, oneSource ? first.productId() : null,
        submitted && oneSource ? first.versionId() : null, json.canonicalHash(sourceEvidence), oneSource ? first.assigneeName() : null,
        "已有资料，" + demands.size() + " 项物料沿用原补录，无需重复填写");
  }

  /** Reopening an owned source does not make an already adopted quotation price missing. */
  private Map<String, com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.PriceItem>
      ownedRevisions(QuoteTechTask task, QuoteTechProduct product) {
    var result = new LinkedHashMap<String, com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.PriceItem>();
    if (product.getLatestSubmittedVersionId() == null) return result;
    var submitted = versions.findVersion(product.getLatestSubmittedVersionId()).orElseThrow();
    if (!Objects.equals(submitted.getProductId(), product.getId())) throw new IllegalStateException("原价格版本不属于本产品");
    var original = content.prices(submitted);
    if (original == null || original.items() == null) return result;
    for (var module : tasks.findModules(product.getId())) {
      if (!"PRICE".equals(module.getModuleType())
          || !Set.of("RETURNED", "EDITING", "READY").contains(Objects.toString(module.getModuleStatus(), ""))) continue;
      for (var row : original.items()) {
        Integer owned = jdbc.queryForObject("""
            SELECT COUNT(*) FROM lp_quote_tech_price_claim
            WHERE material_code=? AND owner_module_id=? AND organization_code=?
              AND business_unit_type=? AND price_unit=? AND currency=?
            """, Integer.class, row.claimKey(task.getBusinessUnitType()), module.getId(), row.organizationCode(),
            task.getBusinessUnitType(), row.unit(), row.currency());
        if (Integer.valueOf(1).equals(owned)) result.put(row.itemKey(), row);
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
          if (value != null && value.items() != null) for (var row : value.items()) {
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
                .stream().filter(row -> content.packageEvidence(row)==null || !"MANUAL".equals(content.packageEvidence(row).kind()))
                .forEach(row -> add(demands, row.getComponentMaterialNo(), "PACKAGE"));
        default -> { }
      }
    }
  }

  private TechnicalDataPriceRequirementsResponse resolve(QuoteTechTask task, QuoteTechProduct product, Map<String, Set<String>> demands, List<String> issues, Set<String> revisionKeys) {
    return resolve(task, product, demands, issues, revisionKeys, drawingInputs(product));
  }

  private List<TechnicalDataDrawingPriceInputs> drawingInputs(QuoteTechProduct product) {
    return tasks.findModules(product.getId()).stream().filter(module -> "MANUFACTURING".equals(module.getModuleType()))
        .map(QuoteTechModule::getCurrentVersionId).filter(Objects::nonNull).findFirst().map(id -> {
          var version = versions.findVersion(id).orElseThrow();
          if (!Objects.equals(product.getId(), version.getProductId())) throw new IllegalStateException("制造件价格依据不属于本产品");
          return TechnicalDataDrawingPriceInputs.from(content.manufacturing(version));
        }).orElse(List.of());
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
      var masters = priceMaterials(code, organization, demand.getValue());
      var declared = drawingInputs.stream().filter(row -> code.equals(row.code())).toList();
      if (declared.stream().map(row -> Arrays.asList(row.unit(), row.purpose(), row.specification())).distinct().count() > 1) {
        issues.add(code + " 的图库补录计价单位、规格或用途不一致，请核对");
        continue;
      }
      var drawing = declared.isEmpty() ? null : declared.getFirst();
      if (masters.size() > 1 || drawing == null && (masters.isEmpty() || masters.getFirst().getUnit() == null
          || masters.getFirst().getUnit().isBlank())) {
        issues.add(code + " 的组织或采购单位尚未核实，请先核对料品档案");
        continue;
      }
      var master = masters.isEmpty() ? null : masters.getFirst();
      String unit = drawing == null ? master.getUnit().trim() : drawing.unit();
      String key =
          json.canonicalHash(
              List.of(code, task.getApplicableOrgCode(), task.getBusinessUnitType(), unit, "CNY"));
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
                demand.getValue().contains("OUTSOURCE_PROCESS_FEE")
                    ? MakePartMaterialPriceResolveService.Purpose.OUTSOURCE_PROCESS_FEE
                    : demand.getValue().contains("SCRAP")
                    ? MakePartMaterialPriceResolveService.Purpose.SCRAP
                    : demand.getValue().contains("PACKAGE")
                        ? MakePartMaterialPriceResolveService.Purpose.PACKAGE
                        : MakePartMaterialPriceResolveService.Purpose.MATERIAL);
        if (resolved == null) throw new IllegalStateException("取价未返回结果");
        price = resolved.getUnitPrice();
        waiting = "WAITING".equals(resolved.getFailureReason());
        if ("OK".equals(resolved.getStatus()) && price != null && price.signum() > 0) {
          status = "AVAILABLE";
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
      if (!Set.of("ERROR", "WAIT_FINANCE_SOURCE").contains(status) && revisionKeys.contains(key)) {
        status = "REVISION";
        message = "修改原补录来源；已采用的月价保持不变";
      }
      if ("MISSING".equals(status) || waiting) {
        var inspectedOwner=inspectOwner(code,task.getApplicableOrgCode(),task.getBusinessUnitType(),unit);
        if(inspectedOwner!=null) {
          var owner=inspectedOwner.owner();
          var original=inspectedOwner.version();
          var entry=inspectedOwner.entry();
          if (!Objects.equals(owner.productId(), product.getId())) {
            boolean complete = entry != null && TechnicalDataPriceRules.validate(entry).isEmpty();
            status = complete ? "SHARED" : "ASSIGNED";
            message = (complete ? "已引用原产品 " : "请在原产品 ")
                + Objects.toString(owner.productMaterialNo(), "任务 " + owner.taskId())
                + (complete ? " 填好的价格，本产品无需重复补录" : " 补齐价格，本产品无需重复填写");
            sharedEvidence.add(List.of(owner, entry == null ? "" : entry));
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
      var owner=inspectOwner("",input.specification(),task.getApplicableOrgCode(),task.getBusinessUnitType(),input.unit());
      if(owner!=null && price==null && Set.of(com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionRetryPolicy.Failure.MISSING,com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionRetryPolicy.Failure.WAITING).contains(problem.reason())) {
        if(Objects.equals(owner.owner().productId(),product.getId())) status="MISSING";
        else { status=owner.entry()!=null && TechnicalDataPriceRules.validate(owner.entry()).isEmpty()?"SHARED":"ASSIGNED";message="SHARED".equals(status)?"原任务已有完整资料，无需重复补录":"请原办理人补齐价格资料"; }
        evidence.add(Arrays.asList(owner.owner(),owner.entry()));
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
    var key=com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceIdentity.claim(code,specification,organization,businessUnit,unit,"CNY");
    var owner=ownership.find(key);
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

  private void addBom(QuoteTechTask task, QuoteTechProduct product, Map<String, Set<String>> demands,
      List<String> issues, boolean requireCompleteBasis) {
    if (addSavedBomDemands(product, demands, issues)) return;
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
    return prepared.getGaps().stream().filter(gap -> !"SPECIAL_PRICE_REQUIRED".equals(gap.getReasonCode())
            && !"OUTSOURCE_FEE_CONFIRMATION_REQUIRED".equals(gap.getReasonCode())).filter(gap -> !(("MISSING_PRICE".equals(gap.getGapType())
        && "WAITING".equals(gap.getReasonCode()) || "PRICE_SOURCE_ERROR".equals(gap.getGapType())
        && Set.of("RAW_PRICE_ERROR", "SCRAP_PRICE_ERROR").contains(Objects.toString(gap.getReasonCode(), "")))
        && reviews != null && reviews.stream().anyMatch(review ->
            Set.of("PENDING", "WAIT_IMPORT").contains(review.status())
                && Objects.equals(gap.getGapMaterialCode(), review.scope().materialCode())))).toList();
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
