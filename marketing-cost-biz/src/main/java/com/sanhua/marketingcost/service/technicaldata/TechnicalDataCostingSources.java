package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.OaFormItem;

import com.sanhua.marketingcost.service.quotebom.QuoteModelBomProducts;
import com.sanhua.marketingcost.entity.QuoteTechDataVersion;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.entity.QuoteTechModule;
import com.sanhua.marketingcost.entity.QuoteTechPackageItem;
import com.sanhua.marketingcost.entity.QuoteTechAuxItem;
import com.sanhua.marketingcost.entity.QuoteTechSalaryItem;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaWorkflowRepository;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import com.sanhua.marketingcost.mapper.OaFormMapper;
import com.sanhua.marketingcost.mapper.QuoteTechModuleMapper;
import com.sanhua.marketingcost.service.EffectiveTechnicalDataException;
import com.sanhua.marketingcost.service.costing.CostingItemConfirmations;
import com.sanhua.marketingcost.service.costing.PlateVacuumPower;
import com.sanhua.marketingcost.service.ingest.QuoteBomContextResolver;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import com.sanhua.marketingcost.util.QuoteProductIdentityUtils;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 正式组树和成本汇总共用的资料选择：公共明确缺失后，才读取唯一的已提交补录来源。 */
@Service
public class TechnicalDataCostingSources implements PlateVacuumPower.CmsCoverage {
  @org.springframework.beans.factory.annotation.Autowired
  private QuoteModelBomProducts modelProducts;

  @org.springframework.beans.factory.annotation.Autowired
  private AcceptedBarePackaging acceptedPackages;
  @org.springframework.beans.factory.annotation.Autowired
  private CostingItemConfirmations itemConfirmations;

  public record Source(String moduleType, QuoteTechTask task, QuoteTechProduct product,
      QuoteTechDataVersion version, Long moduleVersionId) {}
  /** Owned batch read capture. Empty queried details must have explicit map entries. */
  public record Captured(QuoteTechTask task,QuoteTechProduct product,Map<Long,QuoteTechDataVersion> versions,
      List<QuoteTechModule> modules,Map<Long,List<QuoteTechPackageItem>> packageItems,
      Map<Long,List<QuoteTechAuxItem>> auxiliaryItems,Map<Long,List<QuoteTechSalaryItem>> salaryItems,
      TechnicalDataOaWorkflowRepository.Flow flow,String submissionBasis) {
    public Captured {
      Objects.requireNonNull(task);Objects.requireNonNull(product);
      versions=Map.copyOf(versions);modules=List.copyOf(modules);
      packageItems=capturedRows(packageItems);auxiliaryItems=capturedRows(auxiliaryItems);salaryItems=capturedRows(salaryItems);
    }
    QuoteTechDataVersion version(Long id){
      var value=Objects.requireNonNull(versions.get(id),"Missing captured technical version: "+id);
      if(!Objects.equals(id,value.getId()))throw new IllegalArgumentException("Mismatched captured technical version: "+id);
      return value;
    }
    private static <T> Map<Long,List<T>> capturedRows(Map<Long,List<T>> values) {
      var result=new LinkedHashMap<Long,List<T>>();values.forEach((id,rows)->result.put(id,List.copyOf(rows)));return Map.copyOf(result);
    }
    private static <T> List<T> details(Map<Long,List<T>> values,Long id) {
      var rows=Objects.requireNonNull(values.get(id),"Missing captured technical details: "+id);
      for(Object row:rows) {
        Long version=switch(row) {
          case QuoteTechPackageItem item -> item.getVersionId();
          case QuoteTechAuxItem item -> item.getVersionId();
          case QuoteTechSalaryItem item -> item.getVersionId();
          default -> throw new IllegalArgumentException("Unknown captured technical detail");
        };
        if(!Objects.equals(id,version))throw new IllegalArgumentException("Mismatched captured technical detail version: "+id);
      }
      return rows;
    }
  }
  public record Issue(String moduleType, String code, String message) {}
  public record Selection(QuoteBomReadContext context, Map<String, Source> sources,
      List<TechnicalDataSourceFact> publicFacts, List<Issue> issues) {
    public Selection {
      sources = Map.copyOf(sources);
      publicFacts = List.copyOf(publicFacts);
      issues = List.copyOf(issues);
    }
    public void requireReady() {
      if (!issues.isEmpty()) {
        var first = issues.getFirst();
        throw new EffectiveTechnicalDataException(first.code(), context.oaFormItemId(),
            context.accountingMonth(), issues.stream().map(Issue::moduleType).distinct().toList(),
            String.join("；", issues.stream().map(Issue::message).distinct().toList()));
      }
    }
  }

  private final OaFormItemMapper items;
  private final OaFormMapper forms;
  private final QuoteBomContextResolver contexts;
  private final TechnicalDataPublicSourceCheck publicSources;
  private final TechnicalDataSharedModules shared;
  private final QuoteTechnicalDataRepository repository;
  private final TechnicalDataVersionContentCodec content;
  private final TechnicalDataDependencies dependencies;
  @org.springframework.beans.factory.annotation.Autowired
  private TechnicalModuleAcceptance acceptance;
  private final TechnicalDataOaWorkflowRepository workflow;
  private final OaMessageCodec json;
  private final QuoteTechModuleMapper modules;

  public TechnicalDataCostingSources(OaFormItemMapper items, OaFormMapper forms,
      QuoteBomContextResolver contexts, TechnicalDataPublicSourceCheck publicSources,
      TechnicalDataSharedModules shared, QuoteTechnicalDataRepository repository,
      TechnicalDataVersionContentCodec content, TechnicalDataDependencies dependencies,
      TechnicalDataOaWorkflowRepository workflow, OaMessageCodec json, QuoteTechModuleMapper modules) {
    this.items = items;
    this.forms = forms;
    this.contexts = contexts;
    this.publicSources = publicSources;
    this.shared = shared;
    this.repository = repository;
    this.content = content;
    this.dependencies = dependencies;
    this.workflow = workflow;
    this.json = json;
    this.modules = modules;
  }

  private TechnicalDataSharedModuleRepository.Owner materialSource(com.sanhua.marketingcost.entity.OaFormItem item, QuoteBomReadContext context, String type) {
    String original = com.sanhua.marketingcost.util.QuoteProductIdentityUtils.resolveCostingCode(item);
    // 仅型号报价选定 U9 料号后，本行已分派的草稿仍以报价行标识保存。
    if (QuoteModelBomProducts.modelOnly(item) && !Objects.equals(original, context.productCode())) {
      var own = shared.find(new TechnicalDataSharedModules.Scope(null, context.oaFormItemId(),
          context.businessUnitType(), context.priceOrgCode(), context.accountingMonth()), type);
      if (own != null && own.quoteItemId() == context.oaFormItemId() && Objects.equals(own.accountingMonth(), context.accountingMonth())
          && Objects.equals(own.organization(), context.priceOrgCode()) && Objects.equals(own.businessUnit(), context.businessUnitType())) return own;
    }
    String code = Objects.equals(original, context.productCode()) ? item.getMaterialNo() : context.productCode();
    return shared.find(new TechnicalDataSharedModules.Scope(code, context.oaFormItemId(),
          context.businessUnitType(), context.priceOrgCode(), context.accountingMonth()), type);
  }

  /** 完整的图库可以免补下级，但本报价在过滤后更正过的投料仍须采用。绝不借用别单的更正。 */
  private TechnicalDataSharedModuleRepository.Owner localMakePartOwner(QuoteBomReadContext context,
      OaFormItem item, TechnicalDataSourceFact fact) {
    if (fact.moduleType() != TechnicalDataModuleType.MANUFACTURING
        || !"MANUFACTURING_SOURCE_AVAILABLE".equals(fact.reasonCode())) return null;
    var owner = materialSource(item, context, "MANUFACTURING");
    if (owner == null || owner.versionId() == null || !Objects.equals(owner.quoteItemId(), context.oaFormItemId())
        || !Objects.equals(owner.accountingMonth(), context.accountingMonth())) return null;
    var version = repository.findVersion(owner.versionId()).orElseThrow();
    var saved = content.manufacturing(version);
    return saved != null && !saved.makePartUsages().isEmpty() ? owner : null;
  }

  @Transactional
  public Selection select(Long itemId, String month) {
    var context = context(itemId, month);
    var item = items.selectById(itemId);
    var facts = publicSources.checkDataSources(context);
    Map<String, Source> selected = new LinkedHashMap<>();
    List<Issue> issues = new ArrayList<>();
    for (var fact : facts) {
      String type = fact.moduleType().name();
      if (fact.moduleType() == TechnicalDataModuleType.PROFILE && fact.availability() == TechnicalDataAvailability.MISSING) {
        var owner = shared.effectiveRequestedFees(itemId, month);
        if (owner != null) {
          // 费用、属性可来自不同提交版本。仅已生效的本行费用参与核算。
          var source = requireSource(context, owner);
          selected.put("PRODUCT_FEES", new Source("PRODUCT_FEES", source.task(), source.product(),
              source.version(), source.moduleVersionId()));
        }
        if (TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES.equals(fact.reasonCode())) continue;
      }
      if (fact.availability() == TechnicalDataAvailability.AVAILABLE) {
        var owner = localMakePartOwner(context, item, fact);
        if (owner != null) {
          try {
            selected.put(type, requireSource(context, owner));
          } catch (EffectiveTechnicalDataException exception) {
            issues.add(new Issue(type, exception.errorCode(), exception.getMessage()));
          }
        }
        continue;
      }
      if (fact.availability() != TechnicalDataAvailability.MISSING) {
        issues.add(new Issue(type, "TECH_DATA_SOURCE_NOT_CONFIRMED", fact.reason()));
        continue;
      }
      try {
        var owner = materialSource(item, context, type);
        if (owner == null) {
          issues.add(new Issue(type, "TECH_DATA_EFFECTIVE_VERSION_MISSING", fact.reason()));
          continue;
        }
        // 财务检查允许核对本人已提交的资料。正式计价树在 preparationSources 按已认可版本取包装。
        selected.put(type, requireSource(context, owner));
      } catch (EffectiveTechnicalDataException exception) {
        issues.add(new Issue(type, exception.errorCode(), exception.getMessage()));
      }
    }
    return new Selection(context, selected, facts, issues);
  }

  @Override
  public boolean usesCmsElectricity(Long itemId, String month) {
    return cmsElectricity(itemId, month).isPresent();
  }

  java.util.Optional<TechnicalDataSourceFact> cmsElectricity(Long itemId, String month) {
    return publicSources.previewDataSources(context(itemId, month), Set.of(TechnicalDataModuleType.AUXILIARY))
        .stream().filter(fact -> TechnicalVacuumPower.CMS_INCLUDED.equals(fact.reasonCode())).findFirst();
  }

  TechnicalDataSourceFact previewFeeProfile(Long itemId, String month) {
    return publicSources.previewDataSources(context(itemId, month), Set.of(TechnicalDataModuleType.PROFILE))
        .stream().filter(fact -> fact.moduleType() == TechnicalDataModuleType.PROFILE).findFirst().orElseThrow();
  }

  /** 本任务准备阶段可读取图库和补录数量；跨报价仍须原任务全部提交且财务确认。 */
  @Transactional
  public Map<String, Source> preparationSources(Long itemId, String month) {
    return preparationSources(itemId, month, Set.of("DRAWING_BOM", "PACKAGE", "SOLDER", "MANUFACTURING"));
  }

  /** 读取材料数量时只检查调用方实际使用的模块；已有 BOM 展示不重新要求制造件补录。 */
  @Transactional
  public Map<String, Source> preparationSources(Long itemId, String month, Set<String> requiredTypes) {
    var context = context(itemId, month);
    var item = items.selectById(itemId);
    var selected = java.util.EnumSet.noneOf(TechnicalDataModuleType.class);
    for (var type : TechnicalDataModuleType.values()) {
      if (requiredTypes.contains(type.name())) selected.add(type);
    }
    return preparationSources(context, item, requiredTypes, publicSources.checkDataSources(context, selected), false);
  }

  /** Preview retains independent confirmed modules and records unavailable dependencies without creating U9 cards. */
  @Transactional(readOnly=true)
  public Selection previewPreparationSources(Long itemId,String month,Set<String> requiredTypes) {
    var context=context(itemId,month);
    var item=items.selectById(itemId);
    var facts=publicSources.previewDataSources(context);
    var selected=new LinkedHashMap<String,Source>();var issues=new ArrayList<Issue>();
    for(var fact:facts) {
      if(!requiredTypes.contains(fact.moduleType().name())) continue;
      try { selected.putAll(preparationSources(context,item,requiredTypes,List.of(fact),true)); }
      catch(RuntimeException error) {
        issues.add(new Issue(fact.moduleType().name(),error instanceof EffectiveTechnicalDataException e?e.errorCode():"TECH_PREVIEW_SOURCE_FAILED",error.getMessage()));
      }
    }
    return new Selection(context,selected,facts,issues);
  }

  private Map<String,Source> preparationSources(QuoteBomReadContext context,OaFormItem item,
      Set<String> requiredTypes,List<TechnicalDataSourceFact> facts,boolean preview) {
    Long itemId=context.oaFormItemId();String month=context.accountingMonth();
    Map<String, Source> selected = new LinkedHashMap<>();
    for (var fact : facts) {
      String type = fact.moduleType().name();
      if (!requiredTypes.contains(type)) continue;
      boolean hasRelations = fact.availability() == TechnicalDataAvailability.AVAILABLE;
      if (!hasRelations && fact.availability() != TechnicalDataAvailability.MISSING) {
        if (fact.availability() == TechnicalDataAvailability.UNCONFIRMED
            && TechnicalDataPublicSourceCheck.MANUFACTURING_WAIT_FINANCE.equals(fact.reasonCode())) {
          throw new PreparationWaitingForFinance(context, type, fact.reason());
        }
        throw error(context, type, "TECH_DATA_SOURCE_NOT_CONFIRMED", fact.reason());
      }
      var owner = hasRelations ? localMakePartOwner(context, item, fact) : materialSource(item, context, type);
      if (owner == null) continue;
      if (hasRelations && !preview) {
        selected.put(type, requireSource(context, owner));
        continue;
      }
      if (!preview && "BARE_PACKAGE_MISSING".equals(fact.reasonCode())) {
        try {
          selected.put(type, requireSource(context, owner, null, SourceUse.CONFIRMED_PACKAGE));
        } catch (EffectiveTechnicalDataException pending) {
          if (!Set.of("TECH_DATA_TASK_NOT_SUBMITTED", "TECH_DATA_APPROVAL_REQUIRED",
              "TECH_DATA_FINANCE_CONFIRMATION_REQUIRED").contains(pending.errorCode())) throw pending;
          var prior = acceptedPackages == null ? null : acceptedPackages.previous(context, owner, repository);
          if (prior != null) selected.put(type, prior);
        }
        continue;
      }
      var product = repository.findProduct(owner.productId()).orElseThrow();
      if (!Objects.equals(product.getOaFormItemId(), itemId)
          || !Objects.equals(product.getAccountingMonth(), month)) {
        selected.put(type, requireSource(context, owner));
        continue;
      }
      if (!Objects.equals(owner.organization(), context.priceOrgCode())
          || !Objects.equals(owner.businessUnit(), context.businessUnitType())) {
        throw error(context, type, "TECH_DATA_SOURCE_SCOPE_MISMATCH", "补录材料组织与本次报价不一致");
      }
      // 追加板块时原生效版仍在。新板块仅参与本人的预览，原生效版中并无这份材料。
      var task = repository.findTask(owner.taskId()).orElseThrow();
      boolean changed = !TechnicalDataSubmissionState.submitted(owner.moduleStatus());
      if (!preview && changed && TechnicalAdminSupplement.open(task)) continue;
      boolean previewChange = preview && changed;
      Long versionId = previewChange || product.getEffectiveVersionId() == null
          ? owner.versionId() : product.getEffectiveVersionId();
      if (versionId == null) continue;
      var version = repository.findVersion(versionId).orElseThrow();
      if (!Objects.equals(version.getProductId(), product.getId())) {
        throw error(context, type, "TECH_DATA_EFFECTIVE_VERSION_INVALID", "补录材料版本不属于本产品");
      }
      selected.put(type, new Source(type, task, product, version, owner.versionId()));
    }
    return Map.copyOf(selected);
  }

  /** 无公共 BOM 的其他报价只能复用原产品已确认的图库，不能另取一份草稿替代它。 */
  @Transactional
  public Source sharedDrawing(Long itemId, String month) {
    var context = context(itemId, month);
    var item = items.selectById(itemId);
    var owner = materialSource(item, context, "DRAWING_BOM");
    if (owner == null || Objects.equals(owner.quoteItemId(), itemId)
        && Objects.equals(owner.accountingMonth(), month)) return null;
    var source = requireSource(context, owner);
    return content.technicalBom(source.version()) == null ? source : null;
  }

  QuoteBomReadContext context(Long itemId, String month) {
    var item = items.selectById(itemId);
    var form = item == null ? null : forms.selectById(item.getOaFormId());
    if (form == null) throw new IllegalArgumentException("报价产品行不存在：" + itemId);
    YearMonth.parse(month);
    if (QuoteModelBomProducts.modelOnly(item) && modelProducts != null) item = modelProducts.resolve(form, item, month);
    var organization = contexts.resolveOrganization(form, item);
    var now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    return new QuoteBomReadContext(form.getId(), itemId, form.getOaNo(), month,
        form.getBusinessUnitType(), QuoteProductIdentityUtils.resolveCostingCode(item),
        item.getProductName(), item.getSpec(), item.getSunlModel(), organization.priceOrgCode(),
        organization.materialOrganizationCode(), now.toLocalDate(), now);
  }

  // 只认可本单、本款、本月、本轮的采用记录。跨单复用仍须等待原流程确认。
  private boolean ownPackageAccepted(QuoteBomReadContext context, QuoteTechProduct product,
      TechnicalDataOaWorkflowRepository.Flow flow) {
    if (flow == null || !Objects.equals(flow.oaFormId(), context.oaFormId())
        || !Objects.equals(product.getOaFormItemId(), context.oaFormItemId())
        || !Objects.equals(product.getAccountingMonth(), context.accountingMonth())) return false;
    return itemConfirmations.confirmedItems(flow.id(), workflow.submissionReadiness(flow.id()),
        workflow.submittedVersions(flow.id())).test(context.oaFormItemId());
  }

  private enum SourceUse { STANDARD, OWN_PACKAGE_PRICE, CONFIRMED_PACKAGE }

  /** 本产品先用本轮审批通过的包装价检查缺项，报价员确认发生在检查之后。借用仍需原报价员确认。 */
  public Source approvedPackagePrice(TechnicalDataSharedModuleRepository.Owner owner, Long consumingItemId) {
    if (!"PACKAGE".equals(owner.moduleType())) throw new IllegalArgumentException("非包装来源");
    var context = context(owner.quoteItemId(), owner.accountingMonth());
    var use = Objects.equals(consumingItemId, owner.quoteItemId())
        ? SourceUse.OWN_PACKAGE_PRICE : SourceUse.CONFIRMED_PACKAGE;
    var source = requireSource(context, owner, null, use);
    if (!TechnicalDataAdminDirectSave.isPublished(source.task())
        && (acceptance == null || !acceptance.accepted(source.task(), owner.moduleId(), owner.versionId()))) {
      throw error(context, "PACKAGE", "TECH_DATA_APPROVAL_REQUIRED", "包装资料尚未审批通过");
    }
    return source;
  }

  public Source requireSource(QuoteBomReadContext context, TechnicalDataSharedModuleRepository.Owner owner) {
    return requireSource(context, owner, null, SourceUse.STANDARD);
  }

  /** Same final-source rules with no repository, mapper or workflow reads. */
  public Source requireCapturedSource(QuoteBomReadContext context,TechnicalDataSharedModuleRepository.Owner owner,
      Captured captured) {
    return requireSource(context, owner, Objects.requireNonNull(captured), SourceUse.STANDARD);
  }

  private Source requireSource(QuoteBomReadContext context,TechnicalDataSharedModuleRepository.Owner owner,
      Captured captured, SourceUse use) {
    String type = owner.moduleType();
    String label = "PRICE".equals(type) ? "价格" : TechnicalDataSharedModules.label(type);
    if (!Objects.equals(owner.businessUnit(), context.businessUnitType())
        || !Objects.equals(owner.organization(), context.priceOrgCode())
        || Set.of("SALARY", "NET_LOSS").contains(type)
            && YearMonth.parse(owner.accountingMonth()).getYear() != YearMonth.parse(context.accountingMonth()).getYear()) {
      throw error(context, type, "TECH_DATA_SOURCE_SCOPE_MISMATCH", "原补录组织、业务单元或年度不适用于本次报价，请核实原资料");
    }
    var product = captured==null?repository.findProduct(owner.productId()).orElseThrow():captured.product();
    var task = captured==null?repository.findTask(owner.taskId()).orElseThrow():captured.task();
    if(captured!=null && (!Objects.equals(product.getId(),owner.productId()) || !Objects.equals(task.getId(),owner.taskId())
        || !Objects.equals(product.getTaskId(),task.getId())))
      throw error(context,type,"TECH_DATA_EFFECTIVE_VERSION_INVALID","原补录捕获的产品与任务身份不一致");
    if(captured!=null && (!Objects.equals(task.getBusinessUnitType(),owner.businessUnit())
        || !Objects.equals(task.getApplicableOrgCode(),owner.organization())
        || !Objects.equals(product.getAccountingMonth(),owner.accountingMonth())))
      throw error(context,type,"TECH_DATA_SOURCE_SCOPE_MISMATCH","捕获的原任务业务单元、组织或原产品月份与办理来源不一致");
    if (!Integer.valueOf(1).equals(product.getActiveFlag()) || !Integer.valueOf(1).equals(task.getActiveFlag())
        || !(TechnicalDataSubmissionState.submitted(task.getTaskStatus())
            || use == SourceUse.STANDARD && Objects.equals(task.getOaFormId(), context.oaFormId())
                && TechnicalDataSubmissionState.retainsSubmittedMaterials(task.getTaskStatus()))
        || !TechnicalDataSubmissionState.submitted(product.getProductStatus()) || product.getEffectiveVersionId() == null
        || !TechnicalDataSubmissionState.submitted(owner.moduleStatus()) || !TechnicalDataSubmissionState.submitted(owner.versionStatus())) {
      throw error(context, type, "TECH_DATA_TASK_NOT_SUBMITTED", "原补录尚未全部提交：" + label);
    }
    var flow = captured==null?(task.getOaFlowId()==null?null:workflow.findFlow(task.getOaFlowId())):captured.flow();
    if(captured!=null && !Objects.equals(task.getOaFormId(),context.oaFormId()) && flow!=null) {
      if(!Objects.equals(task.getOaFlowId(),flow.id()) || !Objects.equals(task.getOaFormId(),flow.oaFormId()))
        throw error(context,type,"TECH_DATA_FINANCE_CONFIRMATION_REQUIRED","捕获的资料确认不属于原补录流程");
      Objects.requireNonNull(captured.submissionBasis(),"Missing captured technical submission basis");
    }
    // 本单资料确认前须能检查已提交内容；成本发布另行校验报价员本次确认采用的整单资料。
    // 其他报价复用时仍要求原报价员已认可资料，避免把待退回内容当作公共有效依据。
    if (!TechnicalDataAdminDirectSave.isPublished(task)
        && (use == SourceUse.CONFIRMED_PACKAGE || !Objects.equals(task.getOaFormId(), context.oaFormId()))
        && (flow == null || !flow.financeReady() || flow.confirmedFingerprint() == null
        || !flow.confirmedFingerprint().equals(json.canonicalHash(captured==null?workflow.submissionBasis(flow.id()):captured.submissionBasis())))
        && !(use == SourceUse.CONFIRMED_PACKAGE && Objects.equals(task.getOaFormId(), context.oaFormId())
            && ownPackageAccepted(context, product, flow))) {
      throw error(context, type, "TECH_DATA_FINANCE_CONFIRMATION_REQUIRED", "原补录尚未到财务节点并完成资料确认：" + label);
    }
    var version = captured==null?repository.findVersion(product.getEffectiveVersionId()).orElseThrow():captured.version(product.getEffectiveVersionId());
    if (!Objects.equals(version.getProductId(), product.getId()) || !TechnicalDataSubmissionState.submitted(version.getVersionStatus())) {
      throw error(context, type, "TECH_DATA_EFFECTIVE_VERSION_INVALID", "原补录有效版本指针异常");
    }
    var actual = content.fingerprint(version, content.readReferenceSnapshot(version.getReferenceSnapshotJson()),
        captured==null?repository.findPackageItems(version.getId()):Captured.details(captured.packageItems(),version.getId()),
        captured==null?repository.findAuxItems(version.getId()):Captured.details(captured.auxiliaryItems(),version.getId()),
        captured==null?repository.findSalaryItems(version.getId()):Captured.details(captured.salaryItems(),version.getId()));
    if (!Objects.equals(actual, version.getContentFingerprint())) {
      throw error(context, type, "TECH_DATA_CONTENT_FINGERPRINT_MISMATCH", "原补录内容与提交指纹不一致");
    }
    var moduleVersions = captured==null?modules.selectByProductId(product.getId()):captured.modules();
    if(captured!=null) {
      var actualTypes=moduleVersions.stream().map(QuoteTechModule::getModuleType).collect(java.util.stream.Collectors.toSet());
      if(actualTypes.size()!=moduleVersions.size() || !actualTypes.equals(TechnicalDataModuleType.codesForVersion(version.getContentSchemaVersion())))
        throw error(context,type,"TECH_DATA_MODULE_SET_INVALID","原补录模块捕获不完整或重复");
      if(moduleVersions.stream().anyMatch(row->!Objects.equals(row.getProductId(),product.getId())))
        throw error(context,type,"TECH_DATA_EFFECTIVE_VERSION_INVALID","捕获的模块不属于原补录产品");
    }
    if(captured!=null && moduleVersions.stream().anyMatch(row->Integer.valueOf(1).equals(row.getRequiredFlag())
        && !TechnicalDataSubmissionState.submitted(row.getModuleStatus())))
      throw error(context,type,"TECH_DATA_TASK_NOT_SUBMITTED","捕获的原补录仍有未提交必要模块："+label);
    var module = moduleVersions.stream().filter(row -> type.equals(row.getModuleType())).findFirst().orElseThrow();
    if (!Objects.equals(module.getCurrentVersionId(), owner.versionId())) {
      throw error(context, type, "TECH_DATA_SOURCE_CHANGED", "原补录模块版本已变化，请重新检查");
    }
    // 本轮 OA 受理不等于领导审批。批量已捕获的来源不在解析时回查现场。
    boolean needsApproval = version.getTechnicalBomJson() != null || "SALARY".equals(type);
    if (needsApproval && captured == null && acceptance != null && !TechnicalDataAdminDirectSave.isPublished(task)
        && !acceptance.accepted(task, module.getId(), owner.versionId())) {
      throw error(context, type, "TECH_DATA_APPROVAL_REQUIRED", "技术资料待领导审批，审批通过后可核算");
    }
    var submitted = captured==null?repository.findVersion(owner.versionId()).orElseThrow():captured.version(owner.versionId());
    if(captured!=null) {
      if(!Objects.equals(submitted.getProductId(),product.getId()) || !TechnicalDataSubmissionState.submitted(submitted.getVersionStatus())
          || !Objects.equals(module.getId(),owner.moduleId()) || !Objects.equals(module.getProductId(),product.getId()))
        throw error(context,type,"TECH_DATA_EFFECTIVE_VERSION_INVALID","捕获的个人提交版与原产品不一致或尚未提交");
      var submittedHash=content.fingerprint(submitted,content.readReferenceSnapshot(submitted.getReferenceSnapshotJson()),
          Captured.details(captured.packageItems(),submitted.getId()),Captured.details(captured.auxiliaryItems(),submitted.getId()),Captured.details(captured.salaryItems(),submitted.getId()));
      if(!Objects.equals(submittedHash,submitted.getContentFingerprint()))
        throw error(context,type,"TECH_DATA_CONTENT_FINGERPRINT_MISMATCH","原个人提交内容与冻结指纹不一致");
    }
    var stale=captured==null?dependencies.stale(submitted,moduleVersions)
        :dependencies.stale(submitted,moduleVersions,captured.versions(),captured.packageItems());
    if (stale.stream().anyMatch(issue -> type.equals(issue.moduleType()))) {
      throw error(context, type, "TECH_DATA_SOURCE_CHANGED", "原提交补录的引用依据已经变化，请退回原办理人核实");
    }
    return new Source(type, task, product, version, owner.versionId());
  }

  private EffectiveTechnicalDataException error(QuoteBomReadContext context, String module, String code, String message) {
    return new EffectiveTechnicalDataException(code, context.oaFormItemId(), context.accountingMonth(), List.of(module), message);
  }

  static final class PreparationWaitingForFinance extends EffectiveTechnicalDataException {
    PreparationWaitingForFinance(QuoteBomReadContext context, String module, String message) {
      super("TECH_DATA_SOURCE_NOT_CONFIRMED", context.oaFormItemId(), context.accountingMonth(), List.of(module), message);
    }
  }
}
