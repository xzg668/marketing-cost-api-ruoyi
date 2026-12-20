package com.sanhua.marketingcost.service.impl;

import com.sanhua.marketingcost.dto.CostRunContext;
import com.sanhua.marketingcost.dto.CostRunFeeQuery;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.ProductProperty;
import com.sanhua.marketingcost.entity.ThreeExpenseRate;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.service.CostBusinessRuleProvider;
import com.sanhua.marketingcost.service.CostRunCacheLookupService;
import com.sanhua.marketingcost.service.EffectiveTechnicalDataQueryService;
import com.sanhua.marketingcost.service.costing.ProductPropertyCoefficients;
import com.sanhua.marketingcost.service.NetLossRateQuery;
import com.sanhua.marketingcost.service.QuotePricingPeriod;
import com.sanhua.marketingcost.service.costing.CostRunFeeSources;
import com.sanhua.marketingcost.service.costing.CostRunManufacturingSources;
import com.sanhua.marketingcost.service.costing.CostRunPreparedInputs;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.time.Year;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/** Validate each consumer first, then read its exact public inputs together. Does not compute costs. */
@Component
public final class CostRunPublicInputPreparation {
  public record Request(CostRunContext context, Set<String> materialCodes) {
    public Request {
      materialCodes = Collections.unmodifiableSet(new LinkedHashSet<>(materialCodes));
      if (materialCodes.isEmpty() || materialCodes.size() > 256
          || materialCodes.stream().anyMatch(code -> !StringUtils.hasText(code))) {
        throw new IllegalArgumentException("每个核算对象须提供1至256个实际成本料号");
      }
    }
  }

  private final CostRunCostItemServiceImpl costing;
  private final CostRunFeeSources fees;
  private final CostRunManufacturingSources manufacturing;
  private final EffectiveTechnicalDataQueryService technical;
  private final NetLossRateQuery netLoss;
  private final QuotePricingPeriod periods;
  private final MaterialMasterRawMapper materials;
  private final CostRunCacheLookupService propertiesLookup;

  public CostRunPublicInputPreparation(CostRunCostItemServiceImpl costing, CostRunFeeSources fees,
      CostRunManufacturingSources manufacturing, EffectiveTechnicalDataQueryService technical,
      NetLossRateQuery netLoss, QuotePricingPeriod periods, MaterialMasterRawMapper materials,
      CostRunCacheLookupService propertiesLookup) {
    this.costing = costing; this.fees = fees; this.manufacturing = manufacturing;
    this.technical = technical; this.netLoss = netLoss; this.periods = periods;
    this.materials = materials;
    this.propertiesLookup = propertiesLookup;
  }

  /** Keeps each consumer's selected source active only while its own approval is read. */
  @FunctionalInterface
  public interface TechnicalDataScope {
    com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput read(Request request,
        java.util.function.Supplier<com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput> query);
  }

  public List<CostRunPreparedInputs> prepare(List<Request> requests) {
    return prepare(requests, (request, query) -> query.get());
  }

  public List<CostRunPreparedInputs> prepare(List<Request> requests, TechnicalDataScope technicalScope) {
    var stable = List.copyOf(requests);
    if (stable.size() > 64) throw new IllegalArgumentException("公共输入每批最多64个核算对象");
    // Customer-specific approved data must be checked before sharing any public source.
    var dimensions = stable.stream().map(request -> costing.inputDimensions(request.context())).toList();
    for (var request : stable) {
      request.context().setEffectiveTechnicalData(technicalScope.read(request, () -> technical.resolve(
          request.context().getOaFormItemId(), request.context().getPricingMonth())));
    }
    var facts = new LinkedHashMap<Object, List<?>>();
    var materialQueries = new LinkedHashSet<CostRunFeeQuery.Material>();
    for (int i = 0; i < stable.size(); i++) {
      var request = stable.get(i); var scope = dimensions.get(i);
      materialQueries.add(new CostRunFeeQuery.Material(request.context().getProductCode().trim(), scope.organization()));
      request.materialCodes().forEach(code -> materialQueries.add(new CostRunFeeQuery.Material(code.trim(), scope.organization())));
    }
    load(facts, List.copyOf(materialQueries), fees::readMaterial);
    var models = new LinkedHashSet<CostRunFeeQuery.ManufactureModel>();
    for (int i = 0; i < stable.size(); i++) {
      var scope = dimensions.get(i);
      if (scope.oemSelection() != null) continue;
      String code = stable.get(i).context().getProductCode().trim();
      if (!facts.get(new CostRunFeeQuery.Material(code, scope.organization())).isEmpty()) continue;
      var query = ManufactureRateProduct.query(code, scope.model(), scope.organization(), scope.sourceDivision(), null);
      if (query != null) models.add(query);
    }
    load(facts, List.copyOf(models), queries -> ManufactureRateProduct.read(queries, materials));
    var materialFacts = new CostRunPreparedInputs.Catalog(facts);
    var departments = new ArrayList<CostRunFeeQuery.Department>();
    var manufacture = new ArrayList<CostRunFeeQuery.Manufacture>();
    var other = new ArrayList<CostRunFeeQuery.OtherExpense>();
    var propertyCodes = new ArrayList<List<CostRunFeeQuery.Property>>();
    var propertyModels = new LinkedHashSet<CostRunFeeQuery.PropertyModel>();
    var rules = new ArrayList<CostRunFeeQuery.Rule>();
    var ruleMonths = new ArrayList<String>();
    var fallbackMonths = new LinkedHashMap<String, String>();
    int propertyYear = Year.now(CostPricingPeriodUtils.BUSINESS_ZONE).getValue();
    var wages = new ArrayList<CostRunManufacturingSources.Demand>();
    var losses = new ArrayList<NetLossRateQuery.Lookup>();
    for (int i = 0; i < stable.size(); i++) {
      var request = stable.get(i); var context = request.context(); var scope = dimensions.get(i);
      String product = context.getProductCode().trim();
      departments.addAll(costing.departmentRequests(product, scope, materialFacts));
      manufacture.addAll(costing.manufactureRequests(product, request.materialCodes(), scope, materialFacts));
      other.add(new CostRunFeeQuery.OtherExpense(product));
      var master = materialFacts.one(new CostRunFeeQuery.Material(product, scope.organization()), MaterialMasterRaw.class);
      propertyCodes.add(ProductPropertyCoefficients.isPlateOrganization(scope.organization())
          || ProductPropertyCoefficients.isModelOnly(product, scope.model()) ? List.of()
          : ProductPropertyCoefficients.lookupCodes(product, master == null ? null : master.getBareCode()).stream()
              .map(code -> new CostRunFeeQuery.Property(propertyYear, code, scope.unit())).toList());
      String ruleMonth = StringUtils.hasText(scope.accountingMonth())
          ? CostPricingPeriodUtils.normalizePricingMonth(scope.accountingMonth())
          : fallbackMonths.computeIfAbsent(scope.unit(), periods::currentMonth);
      ruleMonths.add(ruleMonth);
      for (String rule : List.of(CostBusinessRuleProvider.CMS_AUX_UPLIFT_RATE,
          CostBusinessRuleProvider.PACKAGE_COMPONENT_COEFFICIENT)) rules.add(new CostRunFeeQuery.Rule(rule, ruleMonth, scope.unit()));
      var approved = context.getEffectiveTechnicalData();
      wages.add(new CostRunManufacturingSources.Demand(scope.year(), scope.unit(), context.getPricingMonth(),
          CostRunManufacturingSources.selectedCodes(request.materialCodes(),product,context.getCmsProductCode()),
          true, approved == null || !approved.auxiliaryRequired(),
          CostRunManufacturingSources.selectedCodes(request.materialCodes(), product,
              approved != null && approved.auxiliaryProductCode() != null
                  ? approved.auxiliaryProductCode() : context.getCmsProductCode())));
      losses.add(new NetLossRateQuery.Lookup(product, scope.model(), scope.organization(), scope.year(), scope.unit()));
    }
    load(facts, departments, fees::readDepartment);
    load(facts, manufacture, fees::readManufacture);
    loadThreeExpenseSelections(facts, dimensions);
    load(facts, other, fees::readOtherExpense);
    // 按优先级分批读取，只为上一级未命中的产品准备后备来源。
    load(facts, propertyCodes.stream().filter(codes -> !codes.isEmpty()).map(List::getFirst).toList(), fees::readProperty);
    var missingFinished = propertyCodes.stream()
        .filter(codes -> codes.size() == 2 && facts.get(codes.getFirst()).isEmpty())
        .map(List::getLast).filter(query -> !facts.containsKey(query)).toList();
    load(facts, missingFinished, fees::readProperty);
    var properties = new ArrayList<CostRunFeeQuery.Property>();
    for (int i = 0; i < stable.size(); i++) {
      var scope = dimensions.get(i);
      var selected = propertyCodes.get(i).stream().filter(query -> !facts.get(query).isEmpty()).findFirst();
      properties.add(selected.orElse(null));
      if (selected.isEmpty() && !ProductPropertyCoefficients.isPlateOrganization(scope.organization())
          && StringUtils.hasText(scope.model()) && StringUtils.hasText(scope.unit())) {
        propertyModels.add(new CostRunFeeQuery.PropertyModel(propertyYear, scope.model().trim(), scope.unit()));
      }
    }
    load(facts, List.copyOf(propertyModels), fees::readPropertyModel);
    var propertyContexts = new LinkedHashSet<CostRunFeeQuery.PropertyContext>();
    for (int i = 0; i < stable.size(); i++) {
      var scope = dimensions.get(i);
      if (!ProductPropertyCoefficients.isPlateOrganization(scope.organization())) {
        propertyContexts.add(new CostRunFeeQuery.PropertyContext(stable.get(i).context().getOaFormItemId(),
            scope.unit(), scope.model()));
      }
    }
    var scopes = List.copyOf(propertyContexts);
    for (var row : propertiesLookup.readPropertyFacts(scopes)) {
      // 批次位置不属于某个产品的核算输入。
      facts.put(scopes.get(row.slot()), List.of(new CostRunFeeQuery.PropertyFacts(0, row.specialId(),
          row.specialAttribute(), row.annualVolume(), row.annualUnit())));
    }
    var modelLookups = new LinkedHashSet<CostRunFeeQuery.U9PropertyModel>();
    for (int i = 0; i < stable.size(); i++) {
      var scope = dimensions.get(i);
      if (ProductPropertyCoefficients.isPlateOrganization(scope.organization())
          || !StringUtils.hasText(scope.model())) continue;
      var raw = propertyCodes.get(i).isEmpty() ? null : materialFacts.one(
          new CostRunFeeQuery.Material(stable.get(i).context().getProductCode().trim(), scope.organization()), MaterialMasterRaw.class);
      if (raw == null || ProductPropertyCoefficients.u9Classification(raw.getProductAttr()) == null) {
        modelLookups.add(new CostRunFeeQuery.U9PropertyModel(scope.model(), scope.organization()));
      }
    }
    if (!modelLookups.isEmpty()) {
      var rows = materials.selectModelAttributes(List.copyOf(modelLookups)).stream().collect(java.util.stream.Collectors.groupingBy(
          row -> new CostRunFeeQuery.U9PropertyModel(row.model(), row.organizationCode())));
      modelLookups.forEach(query -> facts.put(query, rows.getOrDefault(query, List.of())));
    }
    load(facts, rules, fees::readRule);
    var partial = new CostRunPreparedInputs.Catalog(facts);
    var propertyRules = new ArrayList<CostRunFeeQuery.PropertyRule>();
    for (var query : propertyModels) {
      for (var candidate : partial.require(query, ProductProperty.class)) {
        if (!ProductPropertyCoefficients.fixedAtOne(candidate)
            && StringUtils.hasText(candidate.getProductAttr())) {
          propertyRules.add(new CostRunFeeQuery.PropertyRule(query.year(), candidate.getProductAttr(), query.businessUnitType()));
        }
      }
    }
    for (int i = 0; i < stable.size(); i++) {
      var context = stable.get(i).context(); var scope = dimensions.get(i);
      var propertyQuery = properties.get(i);
      if (ProductPropertyCoefficients.isPlateOrganization(scope.organization())) continue;
      for (String attr : List.of("标准品", "非标品")) {
        propertyRules.add(new CostRunFeeQuery.PropertyRule(propertyYear, attr, scope.unit()));
      }
      var property = propertyQuery == null ? null : partial.one(propertyQuery, ProductProperty.class);
      if (property != null && StringUtils.hasText(property.getProductAttr())) {
        propertyRules.add(new CostRunFeeQuery.PropertyRule(propertyYear, property.getProductAttr(), scope.unit()));
      }
      var approved = context.getEffectiveTechnicalData();
      if (approved != null && StringUtils.hasText(approved.productProperty())) {
        propertyRules.add(new CostRunFeeQuery.PropertyRule(propertyYear, approved.productProperty(), scope.unit()));
      }
    }
    load(facts, propertyRules, fees::readPropertyRule);
    var wageFacts = manufacturing.readBatch(wages);
    var lossFacts = netLoss.lookupBatch(losses, fees);
    var catalog = new CostRunPreparedInputs.Catalog(facts);
    var result = new ArrayList<CostRunPreparedInputs>();
    for (int i = 0; i < stable.size(); i++) {
      var request = stable.get(i);
      result.add(new CostRunPreparedInputs(request.context(), request.materialCodes(), wageFacts.get(i),
          catalog, lossFacts.get(i), propertyYear, ruleMonths.get(i)));
    }
    return List.copyOf(result);
  }

  private void loadThreeExpenseSelections(Map<Object,List<?>> facts,
      List<CostRunCostItemServiceImpl.InputDimensions> dimensions) {
    var selections = new LinkedHashMap<CostRunFeeQuery.ThreeExpenseSelection,CostRunCostItemServiceImpl.ThreeExpenseMatchContext>();
    for (var dimension : dimensions) {
      if (dimension.oemSelection() != null) {
        var rate = dimension.compressorRate();
        facts.put(dimension.oemSelection(), rate == null ? List.of() : List.of(rate));
        if (rate != null) continue;
      }
      var match = dimension.threeExpense();
      if (match != null && !StringUtils.hasText(match.missingReason))
        selections.putIfAbsent(match.selection(dimension.unit()),match);
    }
    var scopes = selections.keySet().stream().map(CostRunFeeQuery.ThreeExpenseSelection::scope).distinct().toList();
    var loaded = fees.readThreeExpense(scopes);
    var candidates = new LinkedHashMap<CostRunFeeQuery.ThreeExpense,List<ThreeExpenseRate>>();
    for (int i=0; i<scopes.size(); i++) candidates.put(scopes.get(i),loaded.get(i));
    selections.forEach((key,match) -> {
      var chosen = costing.matchThreeExpenseRateCandidate(match,candidates.get(key.scope()));
      facts.put(key,chosen == null ? List.of() : List.of(chosen));
    });
  }

  private static <Q, T> void load(Map<Object, List<?>> facts, List<Q> requests,
      Function<List<Q>, List<List<T>>> read) {
    var distinct = List.copyOf(new LinkedHashSet<>(requests));
    for (int start = 0; start < distinct.size(); start += 4096) {
      var chunk = distinct.subList(start, Math.min(start + 4096, distinct.size()));
      var rows = read.apply(chunk);
      if (rows.size() != chunk.size()) throw new IllegalStateException("批量公共资料返回数量与请求不一致");
      for (int i = 0; i < chunk.size(); i++) facts.put(chunk.get(i), rows.get(i));
    }
  }
}
