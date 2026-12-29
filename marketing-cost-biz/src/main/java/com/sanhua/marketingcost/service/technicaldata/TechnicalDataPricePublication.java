package com.sanhua.marketingcost.service.technicaldata;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.dto.CostRunContext;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPricePublicationStatus;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.PriceItem;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.mapper.*;
import com.sanhua.marketingcost.service.impl.TechnicalPriceSourceResolverImpl;
import com.sanhua.marketingcost.service.pricing.monthly.VoidedSourceMonthlyPrices;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 审批确认技术内容；参考公式预计算保留，联动公式仍须完成既有财务导入。 */
@Service
public class TechnicalDataPricePublication {
  private static final Logger log = LoggerFactory.getLogger(TechnicalDataPricePublication.class);
  @org.springframework.beans.factory.annotation.Autowired private org.springframework.jdbc.core.JdbcTemplate jdbc;
  private final PriceFixedItemMapper fixed;
  private final PriceLinkedItemMapper linked;
  private final PriceVariableBindingMapper bindings;
  private final TechnicalDataVersionContentCodec codec;
  private final TechnicalDataPriceOwnership ownership;
  private final TechnicalPriceSourceResolverImpl calculator;
  private final QuoteTechnicalDataRepository repository;
  private final VoidedSourceMonthlyPrices monthlyPrices;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private TechnicalDataPendingState pendingState;
  public TechnicalDataPricePublication(PriceFixedItemMapper fixed, PriceLinkedItemMapper linked, TechnicalDataVersionContentCodec codec,
      TechnicalDataPriceOwnership ownership, TechnicalPriceSourceResolverImpl calculator, QuoteTechnicalDataRepository repository,
      PriceVariableBindingMapper bindings, VoidedSourceMonthlyPrices monthlyPrices) {
    this.fixed=fixed; this.linked=linked; this.codec=codec; this.ownership=ownership; this.calculator=calculator;
    this.repository=repository; this.bindings=bindings; this.monthlyPrices=monthlyPrices;
  }

  @Transactional(propagation=Propagation.MANDATORY)
  public void publish(QuoteTechTask task, QuoteTechProduct product, QuoteTechDataVersion version) {
    if (!TechnicalDataSubmissionState.submitted(version.getVersionStatus()) || !Objects.equals(product.getId(),version.getProductId())) throw new IllegalArgumentException("价格发布须使用本产品已提交版本");
    String actual=codec.fingerprint(version,codec.readReferenceSnapshot(version.getReferenceSnapshotJson()),
        repository.findPackageItems(version.getId()),repository.findAuxItems(version.getId()),repository.findSalaryItems(version.getId()));
    if(!Objects.equals(actual,version.getContentFingerprint())) throw new IllegalStateException("价格提交内容与冻结指纹不一致");
    var content=codec.prices(version);
    if (content==null || content.items()==null) return;
    if(pendingState!=null) pendingState.changed(new TechnicalDataPendingState.Change(java.util.Set.of("PRICE"),task.getBusinessUnitType(),content.items().stream().map(PriceItem::materialNo).filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toSet()),java.util.Set.of()));
    for (var item:content.items()) {
      var owner=ownership.personal(product.getId(),item,task.getBusinessUnitType());
      if(owner==null || !Objects.equals(owner.productId(),product.getId())) throw new IllegalStateException(item.materialNo()+" 价格办理来源不一致");
      var issues=TechnicalDataPriceRules.validate(item);
      if(!issues.isEmpty()) throw new IllegalStateException(String.join("；",issues));
      if("FIXED".equals(item.entryMode())) publishFixed(task,version,item);
      else if("REFERENCE".equals(item.entryMode())) publishReference(task,product,version,item);
      // MANUAL 不建立虚假可用记录，TW-17 由财务修正导入后关联原提交版本。
    }
  }

  /** Run inside the same transaction as finance confirmation, or the admin direct approval. */
  @Transactional(propagation=Propagation.MANDATORY)
  public boolean confirmFlow(long flow) {
    var products=jdbc.queryForList("""
        SELECT p.id FROM lp_quote_tech_product p JOIN lp_quote_tech_task t ON t.id=p.task_id
        WHERE t.oa_flow_id=? AND t.active_flag=1 AND p.active_flag=1 AND p.effective_version_id IS NOT NULL ORDER BY p.id
        """,Long.class,flow);
    boolean changed=false;
    for(long product:products) changed |= confirmProduct(product);
    return changed;
  }

  @Transactional(propagation=Propagation.MANDATORY)
  public boolean confirmProduct(long productId) {
    var product=repository.findProduct(productId).orElseThrow();
    var task=repository.findTask(product.getTaskId()).orElseThrow();
    var module=repository.lockModules(productId).stream().filter(m -> "PRICE".equals(m.getModuleType())
        && Integer.valueOf(1).equals(m.getRequiredFlag()) && TechnicalDataSubmissionState.submitted(m.getModuleStatus())).findFirst().orElse(null);
    if (module==null || module.getCurrentVersionId()==null || product.getEffectiveVersionId()==null) return false;
    var version=repository.findVersion(module.getCurrentVersionId()).orElseThrow();
    var content=codec.prices(version);
    if(content==null || content.items()==null) return false;
    String bu=task.getBusinessUnitType();
    boolean changed=false;
    var confirmedFixed = new ArrayList<PriceItem>();
    for(var row:content.items().stream().sorted(Comparator.comparing(r -> r.claimKey(bu))).toList()) {
      var owner=ownership.personal(productId,row,bu);
      if(owner==null || !ownership.confirmed(owner)) continue;
      boolean fixedPrice="FIXED".equals(row.entryMode());
      if(!fixedPrice && !imported(version,row)) continue;
      long winner=ownership.accept(owner,row,bu);
      String table=fixedPrice?"lp_price_fixed_item":"lp_price_linked_item";
      if (winner==module.getId()) {
        if (jdbc.update("UPDATE "+table+" SET technical_publication_status='AVAILABLE',technical_publication_message='资料已确认生效，可按适用范围复用' WHERE technical_version_id=? AND technical_item_key=? AND technical_publication_status='QUOTE_ONLY'",
            version.getId(),row.itemKey())>0) {
          changed=true;
          if (fixedPrice) confirmedFixed.add(row);
        }
        continue;
      }
      var source=ownership.lockedSource(row.claimKey(bu),row.organizationCode(),bu,row.unit(),row.currency());
      if(source==null || source.moduleId()!=winner) throw new IllegalStateException("生效价格来源已变化，请重新检查");
      var old=codec.prices(repository.lockVersion(source.versionId()).orElseThrow()).items().stream()
          .filter(v -> row.claimKey(bu).equals(v.claimKey(bu))).findFirst().orElseThrow();
      boolean equal=fixedPrice && "FIXED".equals(old.entryMode()) && row.unitPrice().compareTo(old.unitPrice())==0;
      String status=equal?"REUSED":"WAIT_FINANCE";
      String detail=equal?"两单价格相同，沿用先前生效价":"补录价格不同，沿用原生效价，请财务核对后决定是否调整";
      detail+="（来源任务 "+source.taskId()+(old.unitPrice()==null?"，联动公式":"，"+old.unitPrice().stripTrailingZeros().toPlainString()+" 元/"+old.unit())+"）";
      changed |= jdbc.update("UPDATE "+table+" SET technical_publication_status=?,technical_publication_message=? WHERE technical_version_id=? AND technical_item_key=? AND technical_publication_status IN ('QUOTE_ONLY','AVAILABLE')",
          status,detail,version.getId(),row.itemKey())>0;
    }
    if (!confirmedFixed.isEmpty()) {
      var packageKeys = TechnicalPackageFixedPrices.packageKeys(confirmedFixed,
          repository.findPackageItems(product.getEffectiveVersionId()));
      monthlyPrices.revisedPackagePrices(bu, task.getAccountingMonth(), productId, version.getId(), packageKeys);
    }
    return changed;
  }

  private boolean imported(QuoteTechDataVersion version,PriceItem row) {
    return Boolean.TRUE.equals(jdbc.queryForObject("""
        SELECT EXISTS(SELECT 1 FROM lp_price_linked_item WHERE technical_version_id=? AND technical_item_key=?
          AND source_upload_batch_id IS NOT NULL AND deleted=0 AND technical_publication_status IN ('QUOTE_ONLY','AVAILABLE'))
        """,Boolean.class,version.getId(),row.itemKey()));
  }

  private void publishFixed(QuoteTechTask task,QuoteTechDataVersion version,PriceItem item) {
    var existing=fixed.selectList(Wrappers.lambdaQuery(PriceFixedItem.class).eq(PriceFixedItem::getTechnicalVersionId,version.getId()).eq(PriceFixedItem::getTechnicalItemKey,item.itemKey()));
    if(!existing.isEmpty()) return;
    var row=new PriceFixedItem(); row.setSourceKind("TECH_SUPPLEMENTAL"); row.setTechnicalVersionId(version.getId()); row.setTechnicalItemKey(item.itemKey());
    row.setTechnicalPublicationStatus("QUOTE_ONLY"); row.setTechnicalPublicationMessage("本单价格已提交，待资料确认后跨单复用");
    row.setMaterialCode(item.materialNo()); row.setSpecModel(publishedSpecification(item)); row.setMaterialName(item.name()); row.setOrgCode(item.organizationCode()); row.setUnit(item.unit()); row.setBusinessUnitType(task.getBusinessUnitType());
    row.setSourceType("PURCHASE_FIXED"); row.setSourceName("技术补录"); row.setSourceSystem("TECH_SUPPLEMENTAL");
    row.setSourceBatchNo("TECH:"+version.getId()); row.setFixedPrice(item.unitPrice()); row.setTaxIncluded(0);
    row.setEffectiveFrom(LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE).toLocalDate()); row.setEffectiveTo(null);
    fixed.insert(row);
  }

  private void publishReference(QuoteTechTask task,QuoteTechProduct product,QuoteTechDataVersion version,PriceItem item) {
    var existing=linked.selectList(Wrappers.lambdaQuery(PriceLinkedItem.class).eq(PriceLinkedItem::getTechnicalVersionId,version.getId()).eq(PriceLinkedItem::getTechnicalItemKey,item.itemKey()));
    if(!existing.isEmpty() && "AVAILABLE".equals(existing.getFirst().getTechnicalPublicationStatus())) return;
    // 已提交内容不可变。按件旧版本的单位冲突已留有失败记录，无需每次检查都重发同一个公式。
    // 仍在使用的图号继续由现有补价校验阻断，重新提交的新版本单独发布。
    if (!existing.isEmpty() && "FAILED".equals(existing.getFirst().getTechnicalPublicationStatus())
        && item.materialNo() != null && item.materialNo().startsWith("DRAW-P")
        && !compatibleReferenceUnit(item.unit(), item.reference().unit())) return;
    var row=new PriceLinkedItem(); row.setSourceKind("TECH_SUPPLEMENTAL"); row.setTechnicalVersionId(version.getId()); row.setTechnicalItemKey(item.itemKey());
    row.setTechnicalPublicationStatus("FAILED"); row.setMaterialCode(item.materialNo()); row.setSpecModel(publishedSpecification(item)); row.setMaterialName(item.name()); row.setOrgCode(item.organizationCode()); row.setUnit(item.unit());
    row.setBusinessUnitType(task.getBusinessUnitType()); row.setPricingMonth(product.getAccountingMonth()); row.setSourceName("技术补录");
    row.setFormulaExpr(item.formula()); row.setFormulaExprCn(item.reference().formulaText()); row.setTaxIncluded(item.reference().taxIncluded());
    row.setEffectiveFrom(LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE).toLocalDate()); row.setEffectiveTo(null); row.setDeleted(0);
    if(item.parameters()!=null) {
      var p=item.parameters();
      // 既有价格变量读取 linked_item 的克值；显式 kg 输入先换为克，公式仍用原规范表达式。
      BigDecimal multiplier="千克".equals(p.weightUnit())?new BigDecimal("1000"):BigDecimal.ONE;
      row.setBlankWeight(p.blankWeight()==null?null:p.blankWeight().multiply(multiplier));
      row.setNetWeight(p.netWeight()==null?null:p.netWeight().multiply(multiplier));
      row.setProcessFee(p.processFee()); row.setAgentFee(p.agentFee());
    }
    if(existing.isEmpty()) {
      linked.insert(row);
      for (var source : item.reference().bindings()) {
        var binding = new PriceVariableBinding();
        binding.setLinkedItemId(row.getId()); binding.setTokenName(source.tokenName());
        binding.setFactorCode(source.factorCode()); binding.setPriceSource(source.priceSource());
        binding.setFactorIdentityId(source.factorIdentityId()); binding.setBuScoped(source.buScoped());
        binding.setEffectiveDate(row.getEffectiveFrom()); binding.setSource("TECH_SUPPLEMENTAL"); binding.setDeleted(0);
        bindings.insert(binding);
      }
    }
    else row=existing.getFirst();
    try {
      String targetUnit = priceUnit(item.unit());
      boolean drawing = item.materialNo() != null && item.materialNo().startsWith("DRAW-P");
      if (drawing ? !compatibleReferenceUnit(item.unit(), item.reference().unit())
          : !Objects.equals(targetUnit, priceUnit(item.reference().unit()))) {
        throw new IllegalArgumentException("参考公式计价单位与本次采购单位不一致，请核实换算依据");
      }
      var parameters = item.parameters();
      if (parameters != null && (parameters.processFee() != null || parameters.agentFee() != null)
          && !Objects.equals("元/" + targetUnit, parameters.feeUnit())) {
        throw new IllegalArgumentException("费用单位与公式计价单位不一致，缺少可靠换算依据");
      }
      var context=CostRunContext.quote(task.getOaNo(),product.getOaFormItemId(),product.getMaterialNo(),null,null,task.getBusinessUnitType(),
          product.getAccountingMonth(),LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE),null);
      context.setPriceOrgCode(task.getApplicableOrgCode()); context.setPriceCheckOnly(true);
      var result=calculator.calculate(row,context);
      boolean usable="OK".equals(result.getCalcStatus()) && result.getPartUnitPrice()!=null && result.getPartUnitPrice().signum()>0;
      row.setTechnicalPublicationStatus(usable?"AVAILABLE":"FAILED");
      row.setTechnicalPublicationMessage(usable?"技术资料已提交，参考公式已通过实际计算":Objects.toString(result.getCalcMessage(),"参考公式未取得有效正数单价"));
    } catch(RuntimeException exception) {
      log.warn("technical reference price publication failed: version={} material={}",version.getId(),item.materialNo(),exception);
      row.setTechnicalPublicationMessage(Objects.toString(exception.getMessage(),"参考公式计算失败"));
    }
    if(row.getTechnicalPublicationMessage().length()>1000) row.setTechnicalPublicationMessage(row.getTechnicalPublicationMessage().substring(0,1000));
    linked.updateById(row);
  }

  static String publishedSpecification(PriceItem item) {
    // Legacy fixed and linked tables allow 64 characters. A coded drawing declaration
    // retains its complete display specification on the submitted version and BOM.
    var spec = item.specification();
    if (spec == null || spec.length() <= 64 || item.materialNo() == null || item.materialNo().isBlank()) return spec;
    return ElectronicDrawingSupplyMode.isPriceCode(item.materialNo())
        || spec.equals(ElectronicDrawingSupplyMode.scrapPriceSpecification(item.materialNo())) ? item.materialNo() : spec;
  }

  static boolean compatibleReferenceUnit(String purchase, String formula) {
    String left = priceUnit(purchase), right = priceUnit(formula);
    if (left == null || left.isBlank() || right == null || right.isBlank()) return false;
    if (left.equals(right)) return true;
    var standard = com.sanhua.marketingcost.service.electronicdrawing.DrawingPurchaseUsage.unit(left);
    return standard != null && standard.equals(com.sanhua.marketingcost.service.electronicdrawing.DrawingPurchaseUsage.unit(right));
  }

  private static String priceUnit(String value) {
    if (value == null) return null;
    String unit = value.trim().replace('，', ',');
    return unit.substring(unit.lastIndexOf(',') + 1).trim();
  }

  public List<TechnicalDataPricePublicationStatus> statuses(QuoteTechDataVersion version) {
    var content=codec.prices(version);
    if(version==null || content==null || content.items()==null) return List.of();
    Map<String,TechnicalDataPricePublicationStatus> published=new HashMap<>();
    fixed.selectList(Wrappers.lambdaQuery(PriceFixedItem.class).eq(PriceFixedItem::getTechnicalVersionId,version.getId()))
        .forEach(row -> published.put(row.getTechnicalItemKey(),new TechnicalDataPricePublicationStatus(row.getTechnicalItemKey(),row.getMaterialCode(),row.getTechnicalPublicationStatus(),row.getTechnicalPublicationMessage())));
    linked.selectList(Wrappers.lambdaQuery(PriceLinkedItem.class).eq(PriceLinkedItem::getTechnicalVersionId,version.getId()))
        .forEach(row -> {
          var previous=published.get(row.getTechnicalItemKey());
          String status=row.getTechnicalPublicationStatus();
          String message=row.getTechnicalPublicationMessage();
          if("AVAILABLE".equals(status) && row.getSourceUploadBatchId()==null) {
            status="WAIT_FINANCE";
            message="技术资料已提交，待报价员整理并导入联动表后核算";
          }
          if(previous==null || !"AVAILABLE".equals(previous.status()))published.put(row.getTechnicalItemKey(),new TechnicalDataPricePublicationStatus(row.getTechnicalItemKey(),row.getMaterialCode(),status,message));
        });
    return content.items().stream().map(item -> {
      if (!TechnicalDataSubmissionState.submitted(version.getVersionStatus())) {
        String message = "DRAFT".equals(version.getVersionStatus())
            ? "价格已保存为草稿，提交生效后可用于核算" : "尚未形成可用补录价格";
        return new TechnicalDataPricePublicationStatus(item.itemKey(), item.materialNo(), version.getVersionStatus(), message);
      }
      if(Set.of("MANUAL","REFERENCE").contains(item.entryMode())) {
        if(published.containsKey(item.itemKey()))return published.get(item.itemKey());
        return new TechnicalDataPricePublicationStatus(item.itemKey(),item.materialNo(),"WAIT_FINANCE","技术资料已提交，待报价员整理并导入联动表后核算");
      }
      return published.getOrDefault(item.itemKey(),new TechnicalDataPricePublicationStatus(item.itemKey(),item.materialNo(),"UNPUBLISHED","已提交，尚未形成可用价格，请重新检查"));
    }).toList();
  }
}
