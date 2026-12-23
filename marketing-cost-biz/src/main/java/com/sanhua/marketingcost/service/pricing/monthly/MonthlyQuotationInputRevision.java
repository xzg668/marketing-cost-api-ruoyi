package com.sanhua.marketingcost.service.pricing.monthly;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.sanhua.marketingcost.entity.BomCostingRow;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.entity.PricePrepareItem;
import com.sanhua.marketingcost.entity.QuoteEffectiveBomNode;
import com.sanhua.marketingcost.mapper.BomCostingRowMapper;
import com.sanhua.marketingcost.mapper.PricePrepareItemMapper;
import com.sanhua.marketingcost.mapper.PriceLinkedItemMapper;
import com.sanhua.marketingcost.mapper.ElectronicDrawingU9UsageMapper;
import com.sanhua.marketingcost.service.electronicdrawing.DrawingPurchaseUsage;
import com.sanhua.marketingcost.mapper.QuoteEffectiveBomNodeMapper;
import com.sanhua.marketingcost.mapper.OaFormItemExtraFieldMapper;
import com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs;
import com.sanhua.marketingcost.service.QuoteCostingWorkspaceService;
import com.sanhua.marketingcost.service.effectivebom.U9BomQuantityBasis;
import com.sanhua.marketingcost.service.quotebom.MonthlyBomSnapshotDetailService;
import com.sanhua.marketingcost.service.impl.OriginalLinkedPublicationSource;
import com.sanhua.marketingcost.service.pricing.CustomerMaterialPrices;
import com.sanhua.marketingcost.service.technicaldata.TechnicalNetWeights;
import com.sanhua.marketingcost.service.materialshape.OutsourceScrapInputs;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.*;
import org.springframework.stereotype.Component;

/** Saved price facts are stable; missing prices and unpriced structural ancestors remain observable. */
@Component
public final class MonthlyQuotationInputRevision implements QuotationMonthlyPriceInputs {
  private final PricePrepareItemMapper preparations;
  private final QuoteEffectiveBomNodeMapper nodes;
  private final QuoteCostingWorkspaceService workspaces;
  private final MonthlyMaterialPrices prices;
  private final MonthlyPriceDocumentCodec codec;
  private final MonthlyPreparationEvidence evidence;
  private final OaFormItemExtraFieldMapper extraFields;
  private final U9BomQuantityBasis quantityBasis;
  private final MonthlyBomSnapshotDetailService snapshots;
  private final BomCostingRowMapper costingRows;
  private final MonthlyQuotationPrices quotationPrices;
  private final PriceLinkedItemMapper linkedItems;
  private final ElectronicDrawingU9UsageMapper drawingUsage;
  private final TechnicalNetWeights netWeights;
  private final OutsourceScrapInputs outsourceScrap;
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.service.financefactor.FinanceFactorPriceReader financeFactors;

  public MonthlyQuotationInputRevision(PricePrepareItemMapper preparations,
      QuoteEffectiveBomNodeMapper nodes, QuoteCostingWorkspaceService workspaces,
      MonthlyMaterialPrices prices, MonthlyPriceDocumentCodec codec, OaFormItemExtraFieldMapper extraFields,
      U9BomQuantityBasis quantityBasis, MonthlyBomSnapshotDetailService snapshots,
      BomCostingRowMapper costingRows, MonthlyQuotationPrices quotationPrices, PriceLinkedItemMapper linkedItems,
      ElectronicDrawingU9UsageMapper drawingUsage, TechnicalNetWeights netWeights, OutsourceScrapInputs outsourceScrap) {
    this.outsourceScrap = outsourceScrap;
    this.netWeights = netWeights;
    this.drawingUsage = drawingUsage;
    this.preparations = preparations;
    this.nodes = nodes;
    this.workspaces = workspaces;
    this.prices = prices;
    this.codec = codec;
    evidence = new MonthlyPreparationEvidence(codec);
    this.extraFields = extraFields;
    this.quantityBasis = quantityBasis;
    this.snapshots = snapshots;
    this.costingRows = costingRows;
    this.quotationPrices = quotationPrices;
    this.linkedItems = linkedItems;
  }

  @Override public Scope read(OaForm form, OaFormItem item, String month) {
    var prepared = preparations.selectList(Wrappers.<PricePrepareItem>lambdaQuery()
        .eq(PricePrepareItem::getOaFormItemId, item.getId())
        .eq(PricePrepareItem::getPeriodMonth, month)
        .eq(PricePrepareItem::getCurrentFlag, 1));
    var workspace = workspaces.find(item.getId(), month).orElse(null);
    List<QuoteEffectiveBomNode> original = workspace == null || workspace.getCurrentBomBuildBatchId() == null
        ? List.of() : nodes.selectList(Wrappers.<QuoteEffectiveBomNode>lambdaQuery()
            .eq(QuoteEffectiveBomNode::getBuildBatchId, workspace.getCurrentBomBuildBatchId()));
    var quantityRevision = quantityBasis.revision(original, snapshots::load);
    var drawingRevision = DrawingPurchaseUsage.revision(drawingUsage, original, CostPricingPeriodUtils.currentPricingDate());
    if (drawingRevision != null)
      quantityRevision = quantityRevision == null ? drawingRevision : quantityRevision + "\n" + drawingRevision;
    String weightRevision = netWeightRevision(item.getBusinessUnitType(), original);
    if (!weightRevision.isEmpty())
      quantityRevision = quantityRevision == null ? weightRevision : quantityRevision + "\n" + weightRevision;
    if (prepared.isEmpty()) return unprepared(quantityRevision);
    var byPath = new HashMap<String, QuoteEffectiveBomNode>();
    original.forEach(node -> byPath.put(MonthlyBomPricingScope.pathKey(node.getNodePath()), node));
    var rows = new LinkedHashMap<PricePrepareItem, MonthlyPreparationInputs>();
    var ids = new TreeSet<Long>();
    var weightRules = new TreeSet<Long>();
    var recoveries = new ArrayList<Map<String, Object>>();
    for (var row : prepared) {
      var input = evidence.read(row, weightRules, recoveries);
      rows.put(row, input);
      if (input != null) input.prices().forEach(price -> {
        if (price.selection().monthlyPriceId() == null)
          throw new IllegalStateException("正式价格准备缺少已采用月价身份");
        ids.add(price.selection().monthlyPriceId());
      });
    }
    // A pending sibling must not make already adopted inputs depend on current source tables again.
    // Entirely old/unprepared history retains its existing discovery path.
    if (rows.values().stream().allMatch(Objects::isNull)) return unprepared(quantityRevision);
    var saved = ids.isEmpty() ? Map.<Long, MonthlyAdoptionPlan.Selection>of()
        : prices.readByIds(item.getBusinessUnitType(), ids);
    var observedRequests=rows.values().stream().filter(Objects::nonNull).flatMap(input->input.prices().stream())
        .map(MonthlyPreparationInputs.Price::request).toList();
    var currentPrices=currentPrices(form,item,month,prepared.getFirst().getTopProductCode(),observedRequests);
    boolean needsAnnual = saved.values().stream().flatMap(value->value.applicability().fragments().stream())
        .anyMatch(fragment->!fragment.annualUsage().equals(AnnualUsageDomain.any()));
    var currentAnnual = needsAnnual ? new AnnualUsageInput(item.getAnnualVolume(), item.getAnnualVolume()==null?null:
        extraFields.selectAnnualVolumeUnit(item.getId())).piecesIfKnown() : null;
    var canonical = new TreeSet<String>();
    if (quantityRevision != null) canonical.add(quantityRevision);
    for (var recovery : recoveries) {
      if (!outsourceScrap.matches(item.getBusinessUnitType(), month, recovery)) {
        canonical.add("OUTSOURCE_RECOVERY_CHANGED:" + recovery.get("parentMaterialCode"));
      }
    }
    if (!weightRules.isEmpty()) {
      for (var rule : linkedItems.correctedWeights(item.getBusinessUnitType(), weightRules)) {
        canonical.add("LINKED_NET_WEIGHT:" + rule.getId() + ":" + rule.getNetWeight().stripTrailingZeros().toPlainString());
      }
    }
    if (workspace != null && workspace.getCurrentBomBuildBatchId() != null
        && requiresProcessingFeeConfirmation(form, item, month, workspace.getCurrentBomBuildBatchId())) {
      // The current source choice must be checked before reusing prepared prices or a saved success.
      canonical.add(MonthlyAdoptionRetryPolicy.Failure.OUTSOURCE_FEE_CONFIRMATION_REQUIRED.name());
    }
    var customer = CustomerMaterialPrices.fromQuotation(form);
    var linkage = new ManufacturingPriceLinkage(codec);
    if (prepared.stream().anyMatch(row -> rows.get(row) != null && linkage.affectsSavedPreparation(row, customer)))
      canonical.add(ManufacturingPriceLinkage.REVISION);
    var boardRequest = observedRequests.stream().filter(request ->
        BoardLinkedQuotationFactors.isBoard(request.family().businessUnitType(), request.priceOrgCode())
            && !request.materialCode().isBlank()).findFirst();
    if (boardRequest.isPresent()
        && saved.values().stream().anyMatch(selection -> BoardLinkedQuotationFactors.applies(codec, selection))) {
      canonical.add(BoardLinkedQuotationFactors.VERSION);
      try {
        var market = BoardLinkedQuotationFactors.commercial(financeFactors, month, boardRequest.get().materialCode());
        canonical.add("BOARD_COMMERCIAL:" + market.batchId() + ":" + market.revision());
      } catch (com.sanhua.marketingcost.service.financefactor.FinanceFactorPriceReader.MissingPublicationException missing) {
        canonical.add("BOARD_COMMERCIAL:UNPUBLISHED");
      }
    }
    if (!customer.isEmpty()
        && saved.values().stream().anyMatch(this::mayNeedQuotationBinding))
      canonical.add(OriginalLinkedPublicationSource.QUOTATION_FACTOR_REVISION);
    if ((customer.copper() != null || customer.zinc() != null)
        && saved.values().stream().anyMatch(price -> appliesHouseholdDemandPolicy(price, customer))) {
      canonical.add(HouseholdMetalCalculation.DEMAND_PRICE_POLICY);
    }
    var unresolved = new TreeSet<String>();
    var suppressed = new HashSet<String>();
    var boundNodes = new HashSet<String>();
    var boundRequests = new ArrayList<MonthlyPriceRequest>();
    var roots = new HashSet<String>();
    var packageRoots = new HashSet<String>();
    rows.forEach((row, input) -> {
      if (input == null) {
        if (row.getQuantity() == null || row.getQuantity().signum() != 0) {
          unresolved.add(row.getMaterialCode());
          unresolvedComponents(row, unresolved);
        }
        return;
      }
      roots.add(input.rootPath());
      if ("PACKAGE_COMPONENT".equals(row.getItemType())) packageRoots.add(input.rootPath());
      var root = byPath.get(input.rootPath());
      boolean rootChanged = root == null && !byPath.isEmpty() || root != null && (row.getQuantity() == null || root.getQtyPerTop() == null
          || root.getQtyPerTop().compareTo(row.getQuantity()) != 0
          || !Objects.equals(row.getMaterialCode(), root.getMaterialCode())
          || !Objects.equals(row.getPriceOrgCode(), root.getPriceOrgCode()));
      boolean applicable = !rootChanged;
      for (var price : input.prices()) {
        var stored = saved.get(price.selection().monthlyPriceId());
        if (!price.selection().equals(stored)) throw new IllegalStateException("价格准备与保存月价依据不一致");
        var request = price.request();
        // Keep the primary material observable so that a new direct price replaces a drawing fallback.
        if (request.drawingUse() != null) unresolved.add(request.drawingUse().bomMaterialCode());
        var latest=currentPrices.get(request);
        if(latest==null || !Objects.equals(latest.monthlyPriceId(),price.selection().monthlyPriceId())) applicable=false;
        var annual = request.annualUsagePieces();
        if (stored.applicability().fragments().stream().anyMatch(fragment -> !fragment.annualUsage().equals(AnnualUsageDomain.any())))
          annual = currentAnnual;
        var current = new MonthlyPriceRequest(request.family(), request.priceOrgCode(),
            conditions(form, request.priceOrgCode()).withMaterialShapeScope(request.conditions().materialShapeScope()), request.priceBasisQuantity(), annual);
        if (!month.equals(request.family().month().toString())
            || !stored.applicability().matches(current)) applicable = false;
        if (MonthlyPreparationPrice.KIND.equals(row.getResultRefType()) && root != null
            && input.uses().stream().anyMatch(use -> use.path().equals(input.rootPath()) && use.request().equals(request))
            && (!sameNode(root, request) || root.getQtyPerTop().abs().compareTo(request.priceBasisQuantity()) != 0))
          applicable = false;
      }
      if (applicable) {
        canonical.add(MonthlyPreparationFingerprint.of(input));
        suppressed.addAll(input.suppressedPaths());
        input.prices().forEach(price -> boundRequests.add(price.request()));
        for (var use : input.uses()) {
          var node = byPath.get(use.path());
          var request = use.request();
          if (node != null && sameNode(node, request)) boundNodes.add(use.path());
        }
      } else {
        input.prices().forEach(price -> unresolved.add(price.request().family().materialCode()));
        unresolved.add(row.getMaterialCode());
        canonical.add("INPUT_CHANGED:" + input.rootPath());
      }
    });
    var household = new TreeSet<String>();
    var parents = new HashSet<String>();
    original.forEach(node -> { if (node.getParentNodeKey() != null) parents.add(node.getParentNodeKey()); });
    for (var node : original) {
      var path = MonthlyBomPricingScope.pathKey(node.getNodePath());
      if (suppressed.contains(path)) continue;
      int slash = path.lastIndexOf('/');
      if (slash > 0 && packageRoots.contains(path.substring(0, slash))
          && ("MANUFACTURE".equals(node.getEffectiveMaterialShape()) || "VIRTUAL".equals(node.getEffectiveMaterialShape()))) {
        canonical.add("PACKAGE_MATERIALS_V2:" + path);
      }
      canonical.add("BOM:" + codec.unwrap(codec.encode(List.of(path, node.getMaterialCode(),
          Objects.toString(node.getMaterialSpec(), ""), Objects.toString(node.getMaterialUnit(), ""),
          Objects.toString(node.getPriceOrgCode(), ""), Objects.toString(node.getQtyPerTop(), ""),
          Objects.toString(node.getEffectiveMaterialShape(), "")))));
      // A structure parent has no ordinary shared price. Only a household source can replace its children.
      if (!boundNodes.contains(path) && boundRequests.stream().noneMatch(request -> sameNode(node, request)
          && node.getQtyPerTop() != null && node.getQtyPerTop().abs().compareTo(request.priceBasisQuantity()) == 0))
        household.add(node.getMaterialCode());
      boolean belowPreparedRoot = roots.stream().anyMatch(root -> path.equals(root) || path.startsWith(root + "/"));
      boolean hasChildren = parents.contains(node.getNodeKey());
      if (!belowPreparedRoot && !hasChildren && node.getQtyPerTop() != null && node.getQtyPerTop().signum() != 0)
        unresolved.add(node.getMaterialCode());
    }
    household.addAll(unresolved);
    return new Scope(MonthlyPriceDocumentCodec.sha256(String.join("\n", canonical)), unresolved, household, true);
  }

  /** Reuse a saved success only when its ordinary price is still the highest applicable source. */
  private Map<MonthlyPriceRequest,MonthlyAdoptionPlan.Selection> currentPrices(OaForm form, OaFormItem item,
      String month,String product,List<MonthlyPriceRequest> observed) {
    var lookup=prices.lookup(observed);
    if(lookup.checkPriority().isEmpty())return lookup.values();
    var current=new HashMap<>(lookup.values());
    var groups=lookup.checkPriority().stream()
        .filter(r -> r.family().month().toString().equals(month))
        .collect(java.util.stream.Collectors.groupingBy(MonthlyPriceRequest::priceOrgCode));
    groups.forEach((org,requests)->{
      var context=new MonthlyMaterialPrices.Context(item.getBusinessUnitType(),form.getOaNo(),item.getId(),
          product,YearMonth.parse(month),LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE),"QUOTE_COSTING",org);
      var variants=new LinkedHashSet<>(requests);
      requests.forEach(request->variants.add(FormulaPricePriority.taxGroup(request)));
      var candidates=prices.resolveCandidates(context,variants);
      for(var request:requests) {
        var result=candidates.values().get(request);
        if(result==null || result.selection().monthlyPriceId()==null)current.remove(request);
        else current.put(request,result.selection());
      }
    });
    return current;
  }

  private boolean requiresProcessingFeeConfirmation(OaForm form, OaFormItem item, String month, String batch) {
    var fees = costingRows.selectList(Wrappers.<BomCostingRow>lambdaQuery()
        .eq(BomCostingRow::getOaFormItemId, item.getId())
        .eq(BomCostingRow::getPeriodMonth, month)
        .eq(BomCostingRow::getBuildBatchId, batch)
        .eq(BomCostingRow::getSettlementRowType, "OUTSOURCED_PROCESS_FEE")
        .ne(BomCostingRow::getQtyPerTop, 0));
    if (fees.isEmpty()) return false;
    var context = new MonthlyMaterialPrices.Context(item.getBusinessUnitType(), form.getOaNo(), item.getId(),
        fees.getFirst().getTopProductCode(), YearMonth.parse(month),
        LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE), "QUOTE_COSTING", fees.getFirst().getPriceOrgCode());
    var inputs = fees.stream().map(row -> new MonthlyQuotationPrices.Item(row.getMaterialCode(), row.getPriceOrgCode(),
        row.getUnit(), row.getMaterialSpec(), null, null, conditions(form, row.getPriceOrgCode()),
        row.getQtyPerTop().abs(), MonthlyQuotationPrices.Purpose.OUTSOURCE_PROCESS_FEE)).toList();
    return quotationPrices.requiresProcessingFeeConfirmation(context, inputs);
  }

  /** 仅跟踪本产品实际制造、委外件的已采用单重，保持其他产品原有的复用依据。 */
  private String netWeightRevision(String businessUnit, List<QuoteEffectiveBomNode> nodes) {
    var materials = new TreeMap<String, Set<String>>();
    for (var node : nodes) {
      if (!TechnicalNetWeights.usesPartWeight(node.getEffectiveMaterialShape())) continue;
      if (node.getPriceOrgCode() == null || node.getMaterialCode() == null) continue;
      materials.computeIfAbsent(node.getPriceOrgCode(), ignored -> new TreeSet<>()).add(node.getMaterialCode());
    }
    var changes = new TreeSet<String>();
    materials.forEach((org, codes) -> netWeights.findAll(businessUnit, org, codes).forEach((code, change) ->
        changes.add("TECH_NET_G|" + org + "|" + code + "|" + change.afterG().stripTrailingZeros().toPlainString())));
    return String.join("\n", changes);
  }

  private static Scope unprepared(String quantityRevision) {
    return quantityRevision == null ? Scope.unprepared()
        : new Scope("UNPREPARED:" + quantityRevision, Set.of(), Set.of(), false);
  }

  private boolean appliesHouseholdDemandPolicy(MonthlyAdoptionPlan.Selection selection, CustomerMaterialPrices customer) {
    if (selection.fact().type() != MonthlyAdoptionPlan.PricingType.HOUSEHOLD_INQUIRY) return false;
    var evidence = codec.decode(codec.wrap(selection.fact().evidence().json()), JsonNode.class).path("metalInputs");
    // A supplied Cu could also have selected Zn from a band under the previous policy.
    return customer.copper() != null && evidence.path("copperGrams").decimalValue().signum() != 0
        || evidence.path("zincGrams").decimalValue().signum() != 0;
  }

  private boolean mayNeedQuotationBinding(MonthlyAdoptionPlan.Selection selection) {
    String document = selection.fact().evidence().json();
    if (!document.contains("sourceFormulaText")) return false;
    var source = codec.decode(codec.wrap(document), JsonNode.class);
    if (!"LINKED".equals(source.path("sourceKind").asText())) return false;
    String publication = source.path("source").path("selectedPublication").path("calculationJson").asText();
    if (publication.isBlank()) return false;
    var rule = codec.decode(codec.wrap(publication), JsonNode.class).path("linkedRule");
    var keys = new HashSet<String>();
    rule.path("factors").forEach(factor -> keys.add(factor.path("canonicalKey").asText()));
    return OriginalLinkedPublicationSource.mayNeedQuotationBinding(rule.path("sourceFormulaText").asText(), keys);
  }

  /** Pending MAKE/PACK rows may still carry the necessary raw/scrap material identities. */
  private void unresolvedComponents(PricePrepareItem row, Set<String> materials) {
    if (row.getInputSnapshotJson() == null || row.getInputSnapshotJson().isBlank()) return;
    var snapshot = codec.decode(codec.wrap(row.getInputSnapshotJson()), com.fasterxml.jackson.databind.JsonNode.class);
    for (var component : snapshot.path("components")) addMaterial(materials, component.path("materialCode").asText());
    for (var component : snapshot.path("rows")) {
      addMaterial(materials, component.path("childMaterialNo").asText());
      addMaterial(materials, component.path("scrapCode").asText());
    }
  }
  private static void addMaterial(Set<String> materials, String code) {
    if (code != null && !code.isBlank()) materials.add(code);
  }

  private static boolean sameNode(QuoteEffectiveBomNode node, MonthlyPriceRequest request) {
    var family = request.family();
    if (request.drawingUse() != null)
      return request.drawingUse().bomMaterialCode().equals(node.getMaterialCode())
          && Objects.equals(request.drawingUse().bomSpecification(), node.getMaterialSpec())
          && request.priceOrgCode().equals(node.getPriceOrgCode())
          && (node.getMaterialUnit() == null || family.unit().equals(node.getMaterialUnit()));
    return (node.getMaterialCode() == null || node.getMaterialCode().isBlank()
            ? family.specificationOnly() && Objects.equals(family.specification(), node.getMaterialSpec())
            : !family.specificationOnly() && family.materialCode().equals(node.getMaterialCode()))
        && request.priceOrgCode().equals(node.getPriceOrgCode())
        && (node.getMaterialUnit() == null || family.unit().equals(node.getMaterialUnit()))
        && Objects.equals(Objects.toString(family.specification(), ""), Objects.toString(node.getMaterialSpec(), ""));
  }

  private static NonCuConditions conditions(OaForm form, String org) {
    if (!"220".equals(org) || !Boolean.TRUE.equals(form.getBoardTender())) return NonCuConditions.empty();
    return new NonCuConditions(new BoardTerms(null, null, true));
  }
}
