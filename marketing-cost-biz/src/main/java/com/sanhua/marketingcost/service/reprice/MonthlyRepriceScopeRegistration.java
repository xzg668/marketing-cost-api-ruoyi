package com.sanhua.marketingcost.service.reprice;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.MonthlyRepriceUncalculated.RetrySelection;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.mapper.MonthlyRepriceContractMapper;
import com.sanhua.marketingcost.mapper.MonthlyRepriceScopeMapper;
import com.sanhua.marketingcost.service.ingest.QuoteBomContextResolver;
import com.sanhua.marketingcost.util.QuoteProductIdentityUtils;
import java.time.YearMonth;
import java.util.*;
import java.util.function.Consumer;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Fixes M historical sources and U customer/product objects before workers can claim the batch. */
@Service
public class MonthlyRepriceScopeRegistration {
  private static final int CHUNK = 200;
  private final MonthlyRepriceScopeMapper scopes;
  private final MonthlyRepriceContractMapper contracts;
  private final QuoteBomContextResolver customers;
  private final ObjectMapper json;

  public MonthlyRepriceScopeRegistration(MonthlyRepriceScopeMapper scopes,
      MonthlyRepriceContractMapper contracts, QuoteBomContextResolver customers, ObjectMapper json) {
    this.scopes=scopes; this.contracts=contracts; this.customers=customers;
    this.json=json.copy().findAndRegisterModules();
  }

  public record SourceSnapshot(QuoteCostRunVersion version, OaForm form, OaFormItem item,
      com.sanhua.marketingcost.service.pricing.monthly.AnnualUsageInput annualUsage) {}
  public record SelectedInput(OaForm form, OaFormItem item,
      com.sanhua.marketingcost.service.pricing.monthly.AnnualUsageInput annualUsage) {}

  public void register(MonthlyRepriceBatch batch, List<QuoteCostRunVersion> versions) {
    requireTransaction();
    var originals=versions.stream().map(QuoteCostRunVersion::getId).collect(java.util.stream.Collectors.toSet());
    var admittedItems=versions.stream().map(QuoteCostRunVersion::getOaFormItemId).collect(java.util.stream.Collectors.toSet());
    var firsts=new HashSet<Long>();
    var all=new ArrayList<>(versions);
    for(var first:scopes.frozenFirsts(batch.getBusinessUnitType(),batch.getGoLiveMonth(),batch.getPricingMonth())) {
      if(admittedItems.contains(first.getOaFormItemId()) && firsts.add(first.getId()) && !originals.contains(first.getId())) all.add(first);
    }
    var items = new HashMap<Long,OaFormItem>();
    chunks(all.stream().map(QuoteCostRunVersion::getOaFormItemId).distinct().toList(),
        ids -> scopes.items(ids).forEach(i -> items.put(i.getId(),i)));
    var forms = new HashMap<Long,OaForm>();
    chunks(items.values().stream().map(OaFormItem::getOaFormId).distinct().toList(),
        ids -> scopes.forms(ids).forEach(f -> forms.put(f.getId(),f)));
    var annualUnits = new HashMap<Long,String>();
    chunks(List.copyOf(items.keySet()), ids -> scopes.annualUnits(ids).forEach(value -> {
      if (annualUnits.containsKey(value.itemId()))
        throw new IllegalStateException("报价年用量单位存在重复配置，不能固定月度来源");
      annualUnits.put(value.itemId(),value.unit());
    }));
    var snapshots=new ArrayList<SourceSnapshot>();
    for (var v:all) {
      var item=items.get(v.getOaFormItemId());
      var form=item==null ? null : forms.get(item.getOaFormId());
      if (form==null || !Objects.equals(form.getOaNo(),v.getOaNo())
          || !Objects.equals(form.getBusinessUnitType(),batch.getBusinessUnitType())
          || !Objects.equals(item.getBusinessUnitType(),batch.getBusinessUnitType())
          || !Objects.equals(QuoteProductIdentityUtils.resolveCostingCode(item),v.getProductCode()))
        throw new IllegalStateException("成功报价的原始产品身份已变化，不能固定月度来源");
      snapshots.add(new SourceSnapshot(v,form,item,
          new com.sanhua.marketingcost.service.pricing.monthly.AnnualUsageInput(item.getAnnualVolume(),annualUnits.get(item.getId()))));
    }
    persist(batch,snapshots,originals,firsts);
  }

  MonthlyRepriceScopeRepair.Changes registerPendingSources(MonthlyRepriceBatch batch,RetrySelection selection,String actor) {
    requireTransaction();
    var rows= selection.allPendingSources() ? scopes.pendingSources(batch.getId())
        : selection.sourceIds().isEmpty() ? List.<MonthlyRepriceScopeMapper.SavedSource>of()
            : scopes.selectedSources(batch.getId(),selection.sourceIds());
    if (!selection.allPendingSources() && rows.size()!=selection.sourceIds().size())
      throw new IllegalArgumentException("所选原报价不属于该调价批次");
    return new MonthlyRepriceScopeRepair(scopes,contracts,customers,json).repair(batch,rows,actor);
  }

  private void persist(MonthlyRepriceBatch batch,List<SourceSnapshot> snapshots,Set<Long> originals,Set<Long> firsts) {
    var byVersion=new HashMap<Long,SourceSnapshot>();
    var candidates=new ArrayList<MonthlyRepriceObjectScope.Candidate>();
    var historicalFirsts=new ArrayList<MonthlyRepriceObjectScope.Candidate>();
    for (var s:snapshots) {
      var v=s.version();
      byVersion.put(v.getId(),s);
      var destination=originals.contains(v.getId()) ? candidates : historicalFirsts;
      destination.add(new MonthlyRepriceObjectScope.Candidate(
          new MonthlyRepriceContract.ObjectIdentity(v.getBusinessUnitType(),v.getOaNo(),v.getOaFormItemId()),
          v.getId(),v.getProductCode(),customers.resolveCustomer(s.form(),null),v.getTrialFinishedAt()));
    }
    var planned=MonthlyFirstQuoteTargets.select(batch.getBusinessUnitType(),YearMonth.parse(batch.getPricingMonth()),candidates,historicalFirsts,firsts);
    var targets=new ArrayList<MonthlyRepriceContractMapper.Target>();
    var owners=new HashMap<Long,MonthlyRepriceContractMapper.Target>();
    for (var plannedTarget:planned) {
      var group=plannedTarget.group();
      var selected=byVersion.get(group.selected().costVersionId());
      // This is a local relation id; full identity uniqueness is enforced independently in MySQL.
      var key="CUSTOMER-"+UUID.randomUUID();
      var request=new LinkedHashMap<String,Object>();
      request.put("contractVersion",1); request.put("scopeVersion",1);
      request.put("sourceCostVersionId",selected.version().getId());
      request.put("customerIdentity",group.identity());
      request.put("selectedInput",new SelectedInput(selected.form(),selected.item(),selected.annualUsage()));
      long firstVersion=plannedTarget.separateFirst() ? selected.version().getId() : 0L;
      var target=new MonthlyRepriceContractMapper.Target(key,selected.version(),batch.getId(),
          group.identity().customerSource().name(),group.identity().customerValue(),group.sources().size(),
          selected.item().getPackageMethod(),write(request),firstVersion);
      targets.add(target);
      group.sources().forEach(s -> owners.put(s.costVersionId(),target));
    }
    chunks(targets, chunk -> {
      contracts.tasksBatch(batch.getRepriceNo(),batch.getPricingMonth(),chunk);
      contracts.objectsBatch(batch.getRepriceNo(),batch.getPricingMonth(),chunk);
    });
    var objectIds=new HashMap<String,Long>();
    scopes.objects(batch.getId()).forEach(o -> objectIds.put(o.calcObjectKey(),o.id()));
    var rows=new ArrayList<MonthlyRepriceScopeMapper.SourceRow>();
    for (var s:snapshots) {
      var v=s.version();
      var owner=Objects.requireNonNull(owners.get(v.getId()),"原报价缺少月度核算对象");
      long id=Objects.requireNonNull(objectIds.get(owner.key()),"月度对象未保存");
      rows.add(new MonthlyRepriceScopeMapper.SourceRow(v.getId(),id,v.getOaNo(),v.getOaFormItemId(),
          null,write(s),owner.financeFirstVersionId()));
    }
    chunks(rows, chunk -> scopes.sources(batch.getId(),chunk));
    scopes.counts(batch.getId(),snapshots.size(),0,planned.size());
    scopes.queueCount(batch.getRepriceNo(),planned.size());
  }

  private String write(Object value) {
    try { return json.writeValueAsString(value); }
    catch (JsonProcessingException ex) { throw new IllegalStateException("月度来源不可保存",ex); }
  }
  private static <T> void chunks(List<T> values,Consumer<List<T>> action) {
    for (int start=0;start<values.size();start+=CHUNK)
      action.accept(values.subList(start,Math.min(start+CHUNK,values.size())));
  }
  private static void requireTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("月度对象登记必须与批次受理处于同一事务");
  }
}
