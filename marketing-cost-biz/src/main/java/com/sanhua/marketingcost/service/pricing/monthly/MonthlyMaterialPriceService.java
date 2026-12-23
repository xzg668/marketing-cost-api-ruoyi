package com.sanhua.marketingcost.service.pricing.monthly;

import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionPlan.*;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionRetryPolicy.Failure;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.*;
import java.util.*;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** One atomic set of adopted facts; BOM planning and product costing stay outside this module. */
public class MonthlyMaterialPriceService implements MonthlyMaterialPrices {
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(MonthlyMaterialPriceService.class);
  public record Dependency(MonthlyPriceRequest request,long monthlyPriceId) {
    public Dependency {Objects.requireNonNull(request);if(monthlyPriceId<=0)throw new IllegalArgumentException("Saved child ID required");}
  }
  public record InquiryPublication(String sourceKind, long batchId, java.time.LocalDateTime publishedAt) {
    public InquiryPublication {
      if (batchId <= 0 || !Set.of("INQUIRY", "HOUSEHOLD_INQUIRY").contains(sourceKind))
        throw new IllegalArgumentException("询价发布批次无效");
      Objects.requireNonNull(publishedAt);
    }
  }
  public record FirstUse(int schemaVersion,Context origin,List<Dependency> dependencies,
      List<com.sanhua.marketingcost.service.pricing.SupplierPriceReview> supplierReviews,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
      boolean specificationOnly,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      Long confirmedPackageItemId,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      InquiryPublication inquiryPublication) {
    public FirstUse(int schemaVersion,Context origin,List<Dependency> dependencies,
        List<com.sanhua.marketingcost.service.pricing.SupplierPriceReview> supplierReviews,
        boolean specificationOnly, Long confirmedPackageItemId) {
      this(schemaVersion,origin,dependencies,supplierReviews,specificationOnly,confirmedPackageItemId,null);
    }
    public java.time.LocalDate priceDate() {
      return (origin == null ? inquiryPublication.publishedAt() : origin.priceAsOfTime()).toLocalDate();
    }
    public FirstUse(int schemaVersion,Context origin,List<Dependency> dependencies,
        List<com.sanhua.marketingcost.service.pricing.SupplierPriceReview> supplierReviews, boolean specificationOnly) {
      this(schemaVersion,origin,dependencies,supplierReviews,specificationOnly,null);
    }
    public FirstUse(int schemaVersion,Context origin,List<Dependency> dependencies,
        List<com.sanhua.marketingcost.service.pricing.SupplierPriceReview> supplierReviews) {
      this(schemaVersion,origin,dependencies,supplierReviews,false);
    }
    public FirstUse {
      if ((origin == null) == (inquiryPublication == null))
        throw new IllegalArgumentException("月价必须有唯一的报价或询价发布依据");
      dependencies=List.copyOf(dependencies);supplierReviews=List.copyOf(supplierReviews);
    }
  }
  private record ConsumerPrice(String organization,String materialCode) {}
  private record Restored(Map<Long,Selection> values,Map<MonthlyPriceFamilyKey,List<MonthlyPriceStorage.StoredPrice>> families,Map<Long,FirstUse> origins) {}
  private com.sanhua.marketingcost.service.pricing.MaterialSpecialPricePolicies specialPolicies;
  public MonthlyMaterialPriceService withSpecialPolicies(com.sanhua.marketingcost.service.pricing.MaterialSpecialPricePolicies policies) { this.specialPolicies=Objects.requireNonNull(policies);return this; }
  private final MonthlyPriceStorage storage;
  private final MonthlyPriceDocumentCodec codec;
  private final MonthlyPriceCandidateResolver sources;
  private final PlatformTransactionManager transactions;
  private final java.time.Duration connectionAcquisitionBudget;
  public MonthlyMaterialPriceService(MonthlyPriceStorage storage,PlatformTransactionManager transactions,MonthlyPriceDocumentCodec codec,MonthlyPriceCandidateResolver sources){
    this(storage,transactions,codec,sources,java.time.Duration.ZERO);
  }
  MonthlyMaterialPriceService(MonthlyPriceStorage storage,PlatformTransactionManager transactions,MonthlyPriceDocumentCodec codec,MonthlyPriceCandidateResolver sources,java.time.Duration connectionAcquisitionBudget){
    this.storage=storage;this.codec=codec;this.sources=sources;
    this.transactions=Objects.requireNonNull(transactions);
    this.connectionAcquisitionBudget=Objects.requireNonNull(connectionAcquisitionBudget);if(connectionAcquisitionBudget.isNegative())throw new IllegalArgumentException("Connection acquisition budget cannot be negative");
  }
  @Override public Lookup lookup(Collection<MonthlyPriceRequest> requests){
    return databaseRead(() -> FormulaPricePriority.forQuotation(requests, lookupSaved(requests), sources, codec));
  }
  private Lookup lookupSaved(Collection<MonthlyPriceRequest> requests){
    var unique=new LinkedHashSet<>(requests);var rows=storage.readFamilies(unique.stream().map(MonthlyPriceRequest::family).toList());
    var complete=restore(rows);var selected=new LinkedHashMap<MonthlyPriceRequest,Selection>();var missing=new LinkedHashSet<MonthlyPriceRequest>();
    var rules=policyRules(unique,complete,false);
    for(var request:unique){var found=matching(request,rows.stream().filter(row->!row.applicability().matches(request)||!row.family().equals(request.family())||policyEligible(request,complete.values().get(row.id()),complete,rules,new HashSet<>())).toList());
      if(found==null)missing.add(request);
      else selected.put(request,complete.values().get(found.id()));}
    // Dependencies retain the saved request aliases, and are never rebuilt from current sources.
    var queue=new ArrayDeque<>(selected.values());
    while(!queue.isEmpty()) {
      var parent=queue.remove();
      for(var dependency:complete.origins().get(parent.monthlyPriceId()).dependencies()) {
        var value=complete.values().get(dependency.monthlyPriceId());
        var previous=selected.putIfAbsent(dependency.request(),value);
        if(previous==null)queue.add(value);
        else if(!previous.equals(value))throw failure(Failure.REPLAN_REQUIRED,"已采用月价的依赖已变化，请重新准备");
      }
    }
    return new Lookup(selected,missing);
  }
  @Override public Candidates resolveCandidates(Context context,Set<MonthlyPriceRequest> requests){
    return databaseRead(()->resolveCandidates(context,requests,Set.of(),false));
  }
  @Override public Candidates resolveScrapCandidates(Context context,Set<MonthlyPriceRequest> requests){
    return databaseRead(()->resolveCandidates(context,requests,Set.of(),true));
  }
  private Candidates resolveCandidates(Context context,Set<MonthlyPriceRequest> requests,Set<Set<MonthlyPriceRequest>> activeBatches,boolean scrap){
    scope(context,requests);
    var initial=scrap ? lookupSaved(requests) : lookup(requests);
    if(activeBatches.contains(requests))throw failure(Failure.INVALID_INPUT,"Cyclic current-source dependency requests");
    var next=new HashSet<>(activeBatches);next.add(Set.copyOf(requests));var active=Set.copyOf(next);
    java.util.function.Function<Set<MonthlyPriceRequest>,Candidates> children=dependencies->resolveCandidates(context,dependencies,active,true);
    var preferred=initial.checkPriority().isEmpty() ? new Candidates(Map.of(),Map.of())
        : higherPrices(context,requests,initial,children);
    var lookup=remainingRequests(requests,initial,preferred);
    var values=new LinkedHashMap<MonthlyPriceRequest,Candidate>();
    lookup.values().forEach((request,value)->values.put(request,new Candidate(value,null)));
    if(lookup.missing().isEmpty())return new Candidates(values,Map.of());
    var missing=new LinkedHashSet<>(lookup.missing());
    missing.removeAll(preferred.values().keySet());
    missing.removeAll(preferred.problems().keySet());
    var invoiceRevisions=storage.invoiceRevisions(missing);
    var resolved=missing.isEmpty() ? preferred
        : merge(preferred,scrap?sources.resolveScrap(context,missing,children):sources.resolve(context,missing,children));
    if(!invoiceRevisions.equals(storage.invoiceRevisions(invoiceRevisions.keySet())))
      throw failure(Failure.REPLAN_REQUIRED,"发票来源在取价期间更新，请重新取价");
    var stamped=new LinkedHashMap<MonthlyPriceRequest,Candidate>();
    resolved.values().forEach((request,candidate)->{
      var revised=storage.withInvoiceRevision(candidate,invoiceRevisions.getOrDefault(request,0L));
      if(revised!=candidate) {
        var before=candidate.selection().fact().evidence().sha256();
        var after=revised.selection().fact().evidence().sha256();
        context.supplierReviews().successfulReviews().stream().filter(binding->binding.evidenceSha256().equals(before)).toList()
            .forEach(binding->context.supplierReviews().add(binding.review(),after));
      }
      stamped.put(request,revised);
    });
    if(specialPolicies!=null) {
      var revised=new LinkedHashMap<MonthlyPriceRequest,Candidate>();
      var allCandidates=new LinkedHashMap<>(values);allCandidates.putAll(stamped);
      for(var request:stamped.keySet())policyIdentity(request,allCandidates,revised,new HashSet<>());
      stamped.clear();stamped.putAll(revised);
    }
    resolved=new Candidates(stamped,resolved.problems());
    var reported=new HashSet<>(resolved.values().keySet());reported.addAll(resolved.problems().keySet());
    if(!reported.containsAll(lookup.missing()))throw failure(Failure.PERSISTENCE_INCOMPLETE,"Source resolver omitted requests");
    scope(context,reported);
    var extra=new LinkedHashSet<>(reported);extra.removeAll(lookup.missing());
    // A dependency callback can discover a concurrent winner for one of the original roots.
    // Verify every claimed saved identity against the database, including those roots.
    resolved.values().forEach((request,candidate)->{if(candidate.selection().monthlyPriceId()!=null)extra.add(request);});
    extra.removeAll(lookup.values().keySet());
    var authoritative=new LinkedHashMap<>(lookup.values());if(!extra.isEmpty())authoritative.putAll(lookupSaved(extra).values());
    authoritative.forEach((request,selection)->values.putIfAbsent(request,new Candidate(selection,null)));
    for(var problem:resolved.problems().keySet())if(authoritative.containsKey(problem))throw failure(lookup.values().containsKey(problem)?Failure.PERSISTENCE_INCOMPLETE:Failure.REPLAN_REQUIRED,"Source problem contradicts an adopted dependency");
    var unadopted=resolved.values().keySet().stream().filter(request->!authoritative.containsKey(request)).toList();
    var occupied=storage.readFamilies(unadopted.stream().map(MonthlyPriceRequest::family).toList());
    var occupiedFacts=restore(occupied);
    var occupiedPolicies=policyRules(resolved.values().keySet(),occupiedFacts,false);
    for(var entry:resolved.values().entrySet()){
      var supplied=entry.getValue().selection();var saved=authoritative.get(entry.getKey());
      if(saved!=null){
        if(supplied.monthlyPriceId()!=null && !supplied.monthlyPriceId().equals(saved.monthlyPriceId()))throw failure(Failure.PERSISTENCE_INCOMPLETE,"Source substituted a saved monthly price identity");
        if(!supplied.applicability().equals(saved.applicability()) || !supplied.fact().equals(saved.fact()))throw failure(lookup.values().containsKey(entry.getKey()) || supplied.monthlyPriceId()!=null?Failure.PERSISTENCE_INCOMPLETE:Failure.REPLAN_REQUIRED,"Source candidate contradicts the adopted fact; replan its parent");
        continue;
      }
      if(supplied.monthlyPriceId()!=null)throw failure(Failure.PERSISTENCE_INCOMPLETE,"Source fabricated a saved monthly price identity");
      if(!supplied.applicability().matches(entry.getKey()))throw failure(Failure.INVALID_INPUT,"Source returned an invalid candidate binding");
      if (initial.values().containsKey(entry.getKey()) && preferred.values().containsKey(entry.getKey())) {
        var rank=priority(entry.getKey(),supplied);
        if(rank.compareTo(priority(entry.getKey(),initial.values().get(entry.getKey())))>=0)
          throw failure(Failure.REPLAN_REQUIRED,"适用月价已变化，请重新取价");
        supplied=rank.upgrade(entry.getKey(),supplied);
      }
      var remaining=Optional.of(supplied.applicability());
      for(var row:occupied)if(row.family().equals(entry.getKey().family()) && policyEligible(entry.getKey(),occupiedFacts.values().get(row.id()),occupiedFacts,occupiedPolicies,new HashSet<>()))remaining=remaining.flatMap(value->value.subtract(row.applicability()));
      if(remaining.isEmpty() || !remaining.get().matches(entry.getKey()))throw failure(Failure.REPLAN_REQUIRED,"Source candidate was occupied; read committed winners again");
      var candidate=entry.getValue();values.put(entry.getKey(),new Candidate(new Selection(null,remaining.get(),candidate.selection().fact()),candidate.householdSourceId()));
    }
    return new Candidates(values,resolved.problems());
  }

  private FormulaPricePriority priority(MonthlyPriceRequest request,Selection selected) {
    return FormulaPricePriority.of(request,selected.fact().evidence(),codec);
  }

  private Candidates higherPrices(Context context,Set<MonthlyPriceRequest> requests,Lookup saved,
      java.util.function.Function<Set<MonthlyPriceRequest>,Candidates> children) {
    var limits=new HashMap<MonthlyPriceRequest,FormulaPricePriority>();
    for(var request:saved.checkPriority()) limits.put(FormulaPricePriority.taxGroup(request),priority(request,saved.values().get(request)));
    var probes=new LinkedHashMap<MonthlyPriceRequest,FormulaPricePriority>();
    for(var request:requests) {
      var rank=limits.get(FormulaPricePriority.taxGroup(request));
      if(rank!=null)probes.put(request,rank);
    }
    return sources.resolveHigher(context,probes,children);
  }

  /** Only retain dependencies reachable from saved winners. A missing tax alternative cannot reopen ordinary pricing. */
  private static Lookup remainingRequests(Set<MonthlyPriceRequest> requests,Lookup saved,Candidates preferred) {
    if(saved.checkPriority().isEmpty())return saved;
    var groups=new HashSet<MonthlyPriceRequest>();
    saved.checkPriority().forEach(r->groups.add(FormulaPricePriority.taxGroup(r)));
    var kept=new LinkedHashMap<MonthlyPriceRequest,Selection>();
    var missing=new LinkedHashSet<MonthlyPriceRequest>();
    var pending=new ArrayDeque<MonthlyPriceRequest>();
    for(var request:requests) {
      if(preferred.values().containsKey(request)||preferred.problems().containsKey(request))missing.add(request);
      else if(saved.values().containsKey(request))pending.add(request);
      else if(!groups.contains(FormulaPricePriority.taxGroup(request)))missing.add(request);
    }
    while(!pending.isEmpty()) {
      var request=pending.remove();
      var selected=saved.values().get(request);
      if(kept.putIfAbsent(request,selected)==null)pending.addAll(selected.fact().dependencies());
    }
    return new Lookup(kept,missing);
  }

  private static Candidates merge(Candidates preferred,Candidates current) {
    if(preferred.values().isEmpty() && preferred.problems().isEmpty())return current;
    var values=new LinkedHashMap<>(preferred.values());
    current.values().forEach((request,candidate)->{
      var previous=values.putIfAbsent(request,candidate);
      if(previous!=null && !previous.equals(candidate))throw failure(Failure.REPLAN_REQUIRED,"联动取价依赖已变化，请重新取价");
    });
    var problems=new LinkedHashMap<>(preferred.problems());problems.putAll(current.problems());
    return new Candidates(values,problems);
  }
  @Override public Map<Long,Selection> readByIds(String unit,Collection<Long> ids){return databaseRead(()->Map.copyOf(restore(storage.readByIds(unit,ids)).values()));}
  /** Reads may also exhaust the bounded monthly pool while other clients are adopting. */
  private <T> T databaseRead(java.util.function.Supplier<T> operation) {
    try { return operation.get(); }
    catch (MonthlyPriceProblem domainFailure) { throw domainFailure; }
    catch (RuntimeException readFailure) {
      if (concurrencyFailure(readFailure)) throw new MonthlyPriceProblem(Failure.TRANSIENT_CONCURRENCY_FAILURE,
          "Monthly price read temporarily unavailable; replan within the original budget", readFailure);
      throw readFailure;
    }
  }


  private Candidate policyIdentity(MonthlyPriceRequest request,Map<MonthlyPriceRequest,Candidate> candidates,
      Map<MonthlyPriceRequest,Candidate> result,Set<MonthlyPriceRequest> active) {
    if(result.containsKey(request))return result.get(request);
    var value=candidates.get(request);
    if(value==null)return null;
    if(!active.add(request))throw failure(Failure.INVALID_INPUT,"物料价格依赖存在循环");
    var revisions=new TreeSet<String>();
    if(value.selection().applicability().specialPolicyRevision()!=null)revisions.add(value.selection().applicability().specialPolicyRevision());
    for(var child:value.selection().fact().dependencies()) {
      var dependency=policyIdentity(child,candidates,result,active);
      if(dependency!=null&&dependency.selection().applicability().specialPolicyRevision()!=null)
        revisions.add(child.family().canonical()+":"+child.priceOrgCode()+":"+dependency.selection().applicability().specialPolicyRevision());
    }
    if(value.selection().monthlyPriceId()==null&&!revisions.isEmpty()&&!value.selection().fact().dependencies().isEmpty()) {
      var selected=value.selection();
      value=new Candidate(new Selection(null,new MonthlyPriceApplicability(selected.applicability().fragments(),
          MonthlyPriceDocumentCodec.sha256(String.join(";",revisions))),selected.fact()),value.householdSourceId());
    }
    active.remove(request);result.put(request,value);return value;
  }

  private Map<MonthlyPriceRequest,com.sanhua.marketingcost.service.pricing.MaterialSpecialPricePolicy> policyRules(
      Collection<MonthlyPriceRequest> roots,Restored complete,boolean lock) {
    if(specialPolicies==null)return Map.of();
    var requests=new LinkedHashSet<>(roots);
    complete.values().values().forEach(value->requests.addAll(value.fact().dependencies()));
    return specialPolicies.read(requests,lock);
  }
  private boolean policyEligible(MonthlyPriceRequest request,Selection selected,Restored complete,
      Map<MonthlyPriceRequest,com.sanhua.marketingcost.service.pricing.MaterialSpecialPricePolicy> rules,Set<Long> active) {
    if(specialPolicies==null)return true;
    if(!specialPolicies.accepts(request,selected,rules.get(request)))return false;
    if(!active.add(selected.monthlyPriceId()))throw failure(Failure.PERSISTENCE_INCOMPLETE,"月价依赖存在循环");
    for(var child:complete.origins().get(selected.monthlyPriceId()).dependencies()) {
      var value=complete.values().get(child.monthlyPriceId());
      if(value==null||!policyEligible(child.request(),value,complete,rules,active))return false;
    }
    active.remove(selected.monthlyPriceId());return true;
  }
  private Restored restore(List<MonthlyPriceStorage.StoredPrice> roots) {
    var rows=new LinkedHashMap<Long,MonthlyPriceStorage.StoredPrice>();roots.forEach(row->rows.put(row.id(),row));
    var metadata=new HashMap<Long,FirstUse>();var pending=new ArrayList<>(roots);
    while(!pending.isEmpty()) {
      var missing=new LinkedHashMap<String,Set<Long>>();
      for(var row:pending) {
        var first=codec.decode(codec.wrap(row.firstUseJson()),FirstUse.class);
        if(first.schemaVersion()!=2)throw failure(Failure.PERSISTENCE_INCOMPLETE,"Unsupported first-use evidence");
        metadata.put(row.id(),first);
        for(var child:first.dependencies())if(!rows.containsKey(child.monthlyPriceId()))
          missing.computeIfAbsent(row.family().businessUnitType(),ignored->new LinkedHashSet<>()).add(child.monthlyPriceId());
      }
      pending.clear();
      for(var group:missing.entrySet()) {
        var loaded=storage.readByIds(group.getKey(),group.getValue());
        if(loaded.size()!=group.getValue().size())throw failure(Failure.PERSISTENCE_INCOMPLETE,"Missing saved price dependency");
        for(var row:loaded)if(rows.putIfAbsent(row.id(),row)==null)pending.add(row);
      }
    }
    var result=new LinkedHashMap<Long,Selection>();
    var families=new LinkedHashMap<MonthlyPriceFamilyKey,List<MonthlyPriceStorage.StoredPrice>>();
    for(var row:rows.values()) {
      var dependencies=new LinkedHashSet<MonthlyPriceRequest>();
      for(var child:metadata.get(row.id()).dependencies()) {
        var saved=rows.get(child.monthlyPriceId());var request=child.request();
        if(saved==null || saved.id()==row.id() || !saved.family().equals(request.family())
            || !saved.applicability().matches(request) || !row.family().businessUnitType().equals(request.family().businessUnitType())
            || !row.family().month().equals(request.family().month()))
          throw failure(Failure.PERSISTENCE_INCOMPLETE,"Saved dependency identity or scope differs");
        dependencies.add(request);
      }
      families.computeIfAbsent(row.family(),ignored->new ArrayList<>()).add(row);
      result.put(row.id(),new Selection(row.id(),row.applicability(),
          new PriceFact(row.pricingType(),row.unitPrice(),row.householdRate(),row.evidence(),dependencies)));
    }
    return new Restored(Map.copyOf(result),families,Map.copyOf(metadata));
  }
  private MonthlyPriceStorage.StoredPrice matching(MonthlyPriceRequest request,Collection<MonthlyPriceStorage.StoredPrice> rows){
    MonthlyPriceStorage.StoredPrice found=null;
    for(var row:rows)if(row.family().equals(request.family()) && row.applicability().matches(request)){
      if(found!=null && found.id()!=row.id()){
        var current=FormulaPricePriority.of(request,found.evidence(),codec);
        var candidate=FormulaPricePriority.of(request,row.evidence(),codec);
        if(current.replaces(candidate,found.applicability()))continue;
        if(!candidate.replaces(current,row.applicability()))throw failure(Failure.PERSISTENCE_INCOMPLETE,"Overlapping saved monthly prices");
      }
      found=row;
    }
    return found;
  }
  @Override public AdoptionResult adopt(Context context,MonthlyAdoptionPlan planned,java.time.Duration remainingBudget) {
    long started=System.nanoTime();Objects.requireNonNull(remainingBudget);Objects.requireNonNull(planned);
    scope(context,planned.selections().keySet());
    scope(context,planned.ordinaryScopeRequests());
    var budget=remainingBudget.compareTo(MonthlyAdoptionRetryPolicy.OPERATION_BUDGET)>0
        ?MonthlyAdoptionRetryPolicy.OPERATION_BUDGET:remainingBudget;
    if(planned.selections().isEmpty() && planned.ordinaryScopeRequests().isEmpty())return result(context,planned);
    var committing=new java.util.concurrent.atomic.AtomicBoolean();
    try {
      return Objects.requireNonNull(transaction(remaining(budget,started)).execute(status->{
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
            new org.springframework.transaction.support.TransactionSynchronization(){
              @Override public void beforeCommit(boolean readOnly){committing.set(true);}
            });
        try {
          return adoptInTransaction(context,planned);
        } catch (MonthlyPriceProblem | org.springframework.dao.DataIntegrityViolationException
            | org.springframework.dao.InvalidDataAccessResourceUsageException knownFailure) {
          throw knownFailure;
        } catch (RuntimeException error) {
          // Connector/J can lose the socket error while closing its statement timer. Check the
          // already-bound connection before Spring rolls it back and drops the transaction holder.
          if (currentConnectionClosed()) throw interruptedBeforeCommit(error);
          throw error;
        }
      }));
    } catch(MonthlyPriceProblem expected) {
      throw expected;
    } catch(DataAccessException | org.springframework.transaction.TransactionException error) {
      logAdoptionError(context, error, started, committing.get());
      if (!committing.get()) {
        Throwable original = originalTransactionFailure(error);
        if (original instanceof MonthlyPriceProblem problem) throw problem;
        if (concurrencyFailure(original)) throw interruptedBeforeCommit(error);
      }
      // A lost commit response is recovered from immutable prices, without a separate receipt table.
      try {
        var read=transaction(remaining(budget,started));
        var saved=read.execute(status->{lockAndCheckScope(planned);return lookupSaved(planned.selections().keySet());});
        if(saved!=null && saved.missing().isEmpty()) {
          var actual=new MonthlyAdoptionPlan(saved.values(),planned.uses(),planned.suppressedPaths(),planned.ordinaryScopeRequests());
          if(MonthlyAdoptionPlanConsistency.verify(planned,actual).outcome()==MonthlyAdoptionPlanConsistency.Outcome.CONSISTENT)
            return result(context,actual);
        }
      } catch(RuntimeException recovery) {error.addSuppressed(recovery);}
      throw new MonthlyPriceProblem(committing.get()?Failure.COMMIT_OUTCOME_UNKNOWN:Failure.PERSISTENCE_INCOMPLETE,
          "Monthly price transaction could not be confirmed; retry reads saved prices first",error);
    }
  }

  private boolean currentConnectionClosed() {
    if (!(transactions instanceof org.springframework.jdbc.datasource.DataSourceTransactionManager jdbc)
        || jdbc.getDataSource() == null) return false;
    Object resource = org.springframework.transaction.support.TransactionSynchronizationManager.getResource(jdbc.getDataSource());
    if (!(resource instanceof org.springframework.jdbc.datasource.ConnectionHolder holder)) return false;
    try {
      return holder.getConnection().isClosed();
    } catch (java.sql.SQLException inspectionFailure) {
      return concurrencyFailure(inspectionFailure);
    }
  }

  private static MonthlyPriceProblem interruptedBeforeCommit(Throwable cause) {
    return new MonthlyPriceProblem(Failure.TRANSIENT_CONCURRENCY_FAILURE,
        "月价提交前发生临时数据库冲突或连接中断，重试时会先核对已存价格", cause);
  }

  private static void logAdoptionError(Context context, RuntimeException error, long started, boolean committing) {
    java.sql.SQLException sql = null;
    Throwable root = originalTransactionFailure(error);
    for (Throwable cause = root; cause != null; cause = cause.getCause()) {
      root = cause;
      if (sql == null && cause instanceof java.sql.SQLException jdbcError) sql = jdbcError;
    }
    log.warn("Monthly price adoption database error: oaNo={}, itemId={}, phase={}, elapsedMs={}, exception={}, root={}, sqlState={}, vendorCode={}",
        context.oaNo(), context.oaFormItemId(), committing ? "COMMIT" : "PRE_COMMIT",
        java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
        error.getClass().getSimpleName(), root.getClass().getSimpleName(),
        sql == null ? null : sql.getSQLState(), sql == null ? null : sql.getErrorCode());
  }

  /** 调价换用新价时与旧价停用、关联产品入队共用已有事务。 */
  AdoptionResult adoptInTransaction(Context context,MonthlyAdoptionPlan planned) {
    scope(context,planned.selections().keySet());
    scope(context,planned.ordinaryScopeRequests());
    if(specialPolicies!=null) {
      var rules=specialPolicies.read(planned.selections().keySet(),true);
      for(var entry:planned.selections().entrySet()) if(!specialPolicies.accepts(entry.getKey(),entry.getValue(),rules.get(entry.getKey())))
        throw failure(Failure.REPLAN_REQUIRED,"物料限定价格配置已变化，请重新准备价格");
    }
    storage.lockAndCheckSupplierRatios(context,planned);
    lockAndCheckScope(planned);
    var existing=lookupSaved(planned.selections().keySet());var resolved=new LinkedHashMap<MonthlyPriceRequest,Selection>();
    var rows=new ArrayList<>(storage.readFamilies(planned.selections().keySet().stream().map(MonthlyPriceRequest::family).toList()));
    for(var request:planned.selections().keySet())save(request,context,planned,existing.values(),resolved,rows,new HashSet<>());
    var actual=new MonthlyAdoptionPlan(resolved,planned.uses(),planned.suppressedPaths(),planned.ordinaryScopeRequests());
    var checked=MonthlyAdoptionPlanConsistency.verify(planned,actual);
    if(checked.outcome()!=MonthlyAdoptionPlanConsistency.Outcome.CONSISTENT)
      throw failure(checked.outcome()==MonthlyAdoptionPlanConsistency.Outcome.REPLAN_REQUIRED
          ?Failure.REPLAN_REQUIRED:Failure.INVALID_PLAN,checked.conflicts().toString());
    return result(context,actual);
  }

  private void lockAndCheckScope(MonthlyAdoptionPlan planned) {
    storage.lockAndCheckFinance(planned);
    var observed=new LinkedHashSet<>(planned.selections().keySet());
    observed.addAll(planned.ordinaryScopeRequests());
    var families = observed.stream().map(MonthlyPriceRequest::family).toList();
    var selections = planned.selections().values();
    if (!selections.isEmpty() && selections.stream().allMatch(price -> price.monthlyPriceId() != null)) {
      storage.lockFamilies(families, true);
    } else {
      storage.lockFamilies(families);
    }
    var scopeWinners=lookupSaved(planned.ordinaryScopeRequests());
    for(var request:planned.ordinaryScopeRequests()) {
      var winner=scopeWinners.values().get(request);
      if(winner!=null && winner.fact().type()==PricingType.HOUSEHOLD_INQUIRY)
        throw failure(Failure.REPLAN_REQUIRED,"An ordinary BOM node was adopted as household; rebuild the scope");
    }
  }

  private Selection save(MonthlyPriceRequest request,Context context,MonthlyAdoptionPlan planned,
      Map<MonthlyPriceRequest,Selection> existing,Map<MonthlyPriceRequest,Selection> resolved,
      List<MonthlyPriceStorage.StoredPrice> rows,Set<MonthlyPriceRequest> active) {
    if(resolved.containsKey(request))return resolved.get(request);
    var saved=existing.get(request);
    var proposed=planned.selections().get(request);
    if(saved!=null && proposed!=null && proposed.monthlyPriceId()==null
        && priority(request,proposed).replaces(priority(request,saved),proposed.applicability()))saved=null;
    if(saved==null) {
      var staged=matching(request,rows.stream().filter(row->Objects.equals(row.applicability().specialPolicyRevision(),planned.selections().get(request).applicability().specialPolicyRevision())).toList());
      if(staged!=null)saved=resolved.values().stream().filter(value->value.monthlyPriceId().equals(staged.id())).findFirst().orElse(null);
    }
    if(saved!=null){
      resolved.put(request,saved);
      // A NORMAL winner can introduce saved dependencies absent from a HOUSEHOLD candidate.
      // Carry that complete fact graph into comparison so the conflict triggers a full replan.
      for(var dependency:saved.fact().dependencies()) {
        if(!resolved.containsKey(dependency) && !existing.containsKey(dependency))
          throw failure(Failure.PERSISTENCE_INCOMPLETE,"Saved price dependency was not restored");
        save(dependency,context,planned,existing,resolved,rows,active);
      }
      return saved;
    }
    if(!active.add(request))throw failure(Failure.INVALID_PLAN,"Cyclic price dependency");
    if(proposed==null)throw failure(Failure.INVALID_PLAN,"Price dependency absent from plan");
    if(proposed.monthlyPriceId()!=null)
      throw failure(Failure.REPLAN_REQUIRED,"已采用月价不再适用于当前取价，请重新取价");
    var dependencies=new ArrayList<Dependency>();
    for(var child:proposed.fact().dependencies())
      dependencies.add(new Dependency(child,save(child,context,planned,existing,resolved,rows,active).monthlyPriceId()));
    active.remove(request);
    var coverage=Optional.of(proposed.applicability());
    for(var occupied:rows)if(occupied.family().equals(request.family()))coverage=coverage.flatMap(value->value.subtract(occupied.applicability()));
    if(coverage.isEmpty() || !coverage.get().matches(request) || !coverage.get().equals(proposed.applicability()))
      throw failure(Failure.REPLAN_REQUIRED,"Candidate coverage changed before commit");
    var first=new FirstUse(2,context,dependencies,reviews(context,Map.of(request,proposed)),
        request.family().specificationOnly(),request.family().confirmedPackageItemId());
    var row=storage.insertPrice(request.family(),proposed.applicability(),proposed.fact(),householdSourceId(proposed),
        codec.unwrap(codec.encode(first)),context.actor());
    rows.add(row);
    saved=new Selection(row.id(),row.applicability(),proposed.fact());resolved.put(request,saved);
    return saved;
  }

  private AdoptionResult result(Context context,MonthlyAdoptionPlan plan) {
    return new AdoptionResult(plan,reviews(context,plan.selections()));
  }
  private List<com.sanhua.marketingcost.service.pricing.SupplierPriceReview> reviews(Context context,Map<MonthlyPriceRequest,Selection> selections) {
    var evidence=new HashMap<ConsumerPrice,Set<String>>();
    selections.forEach((request,selection)->{
      var organizations=new HashSet<>(Set.of(request.priceOrgCode()));
      // The source remains in its actual organization when used as a fallback. Retain only
      // reviews for the consumer or that captured source, with the exact selected evidence.
      var source=codec.decode(codec.wrap(selection.fact().evidence().json()),com.fasterxml.jackson.databind.JsonNode.class).path("source");
      var selected=source.has("selected")?source.path("selected"):source.path("selectedRule");
      for(String field:List.of("orgCode","priceOrgCode","org_code","price_org_code"))
        if(Set.of("210","220").contains(selected.path(field).asText()))organizations.add(selected.path(field).asText());
      for(String organization:organizations)evidence.computeIfAbsent(
          new ConsumerPrice(organization,request.family().materialCode()),ignored->new HashSet<>()).add(selection.fact().evidence().sha256());
    });
    return context.supplierReviews().successfulReviews().stream().filter(binding->{
      var scope=binding.review().scope();
      return Objects.equals(scope.businessUnitType(),context.businessUnitType()) && Objects.equals(scope.oaNo(),context.oaNo())
          && Objects.equals(scope.oaFormItemId(),context.oaFormItemId()) && Objects.equals(scope.periodMonth(),context.month().toString())
          && Objects.equals(scope.pricingDate(),context.priceAsOfTime().toLocalDate())
          && evidence.getOrDefault(new ConsumerPrice(scope.orgCode(),scope.materialCode()),Set.of()).contains(binding.evidenceSha256());
    }).map(com.sanhua.marketingcost.service.pricing.SupplierPriceReviewContext.SuccessfulReview::review).distinct().toList();
  }
  private Long householdSourceId(Selection selection){
    if(selection.fact().type()!=PricingType.HOUSEHOLD_INQUIRY)return null;
    try{var field=new com.fasterxml.jackson.databind.ObjectMapper().readTree(selection.fact().evidence().json()).path("householdSourceId");if(!field.isIntegralNumber() || !field.canConvertToLong() || field.longValue()<=0)throw failure(Failure.EVIDENCE_UNAVAILABLE,"Household evidence lacks its immutable source identity");return field.longValue();}
    catch(java.io.IOException invalid){throw new MonthlyPriceProblem(Failure.EVIDENCE_UNAVAILABLE,"Household evidence cannot be read",invalid);}
  }
  private static void scope(Context context,Collection<MonthlyPriceRequest> requests){Objects.requireNonNull(context);for(var request:requests)if(!context.businessUnitType().equals(request.family().businessUnitType()) || !context.month().equals(request.family().month()))throw failure(Failure.INVALID_INPUT,"Requests do not belong to the adoption business unit and month");}
  private static MonthlyPriceProblem failure(Failure reason,String message){return new MonthlyPriceProblem(reason,message);}
  private TransactionTemplate transaction(java.time.Duration remaining){
    Objects.requireNonNull(remaining);long seconds=remaining.minus(connectionAcquisitionBudget).getSeconds();
    if(seconds<1)throw failure(Failure.TRANSIENT_CONCURRENCY_FAILURE,"Insufficient budget for another database transaction");
    var result=new TransactionTemplate(transactions);result.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);result.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);result.setTimeout((int)Math.min(3,seconds));return result;
  }
  private static java.time.Duration remaining(java.time.Duration budget,long started){return budget.minus(java.time.Duration.ofNanos(System.nanoTime()-started));}
  // When rollback fails, Spring stores the exception from the transactional work outside getCause().
  private static Throwable originalTransactionFailure(Throwable error) {
    if (error instanceof org.springframework.transaction.TransactionSystemException transaction
        && transaction.getApplicationException() != null)
      return transaction.getApplicationException();
    return error;
  }

  private static boolean concurrencyFailure(Throwable failure){
    for(Throwable cause=failure;cause!=null;cause=cause.getCause()){
      Throwable original = originalTransactionFailure(cause);
      if (original != cause) return concurrencyFailure(original);
      if (cause instanceof java.net.SocketTimeoutException) return true;
      if(cause instanceof java.sql.SQLTransientConnectionException || cause instanceof java.sql.SQLTimeoutException || cause instanceof org.springframework.dao.QueryTimeoutException || cause instanceof org.springframework.transaction.TransactionTimedOutException)return true;
      if(cause instanceof java.sql.SQLException sql && (sql.getErrorCode()==1213 || sql.getErrorCode()==1205 || sql.getSQLState()!=null && sql.getSQLState().startsWith("08")))return true;
    }
    return false;
  }
}
