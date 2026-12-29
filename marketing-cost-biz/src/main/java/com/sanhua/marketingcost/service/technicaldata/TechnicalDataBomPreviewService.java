package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewRequest;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse.Identity;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse.State;
import com.sanhua.marketingcost.dto.quotebom.QuoteEffectiveBomResponse;
import com.sanhua.marketingcost.entity.BomRawHierarchy;
import com.sanhua.marketingcost.entity.BomCostingRow;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.service.QuoteEffectiveBomApplicationService;
import com.sanhua.marketingcost.service.QuoteProductBomCostingBuildService;
import com.sanhua.marketingcost.service.quotebom.CurrentU9BomGateway;
import com.sanhua.marketingcost.service.quotebom.CurrentU9BomResult;
import com.sanhua.marketingcost.service.quotebom.MonthlyBomSnapshotDetailService;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingPreparationSource;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Resolves authorized current rows, then calls the existing effective-tree and settlement rules. */
@Service
public class TechnicalDataBomPreviewService {
  private final TechnicalDataPreviewContext contexts;
  private final CurrentU9BomGateway u9;
  @org.springframework.beans.factory.annotation.Autowired
  private OemCompressorPricing compressors;
  private final MonthlyBomSnapshotDetailService monthly;
  private final TechnicalBomAbsenceQuery absence;
  private final TechnicalBomApplicationService references;
  private final TechnicalBomValidation validation;
  private final TechnicalBomSavedSourceQuery saved;
  private final TechnicalDataReadPolicy reads;
  private final ElectronicDrawingPreparationSource drawings;
  private final QuoteEffectiveBomApplicationService effective;
  private final QuoteProductBomCostingBuildService settlement;
  private final OaMessageCodec json;
  private final TechnicalDataCostingSources costingSources;
  private final EffectiveTechnicalDataQueryServiceImpl materialInputs;
  private final TechnicalBomContributions contributions;
  private final TechnicalManufacturingInputs manufacturing;
  private final TechnicalBomCostingInputs completeInputs;
  private final TechnicalDataTaskRepository tasks;
  private final TechnicalDataInputPreviewService inputChecks;
  private final TechnicalDataManufacturingBomSource manufacturingNodes;
  private final TechnicalDataPackageSourceCheck packagingSources;
  private final TechnicalDataProductMaterialCheck productMaterials;
  public TechnicalDataBomPreviewService(TechnicalDataPreviewContext contexts,CurrentU9BomGateway u9,
      MonthlyBomSnapshotDetailService monthly,TechnicalBomAbsenceQuery absence,TechnicalBomApplicationService references,
      TechnicalBomValidation validation,TechnicalBomSavedSourceQuery saved,TechnicalDataReadPolicy reads,
      ElectronicDrawingPreparationSource drawings,QuoteEffectiveBomApplicationService effective,
      QuoteProductBomCostingBuildService settlement,OaMessageCodec json,TechnicalDataCostingSources costingSources,
      EffectiveTechnicalDataQueryServiceImpl materialInputs,TechnicalBomContributions contributions,
      TechnicalManufacturingInputs manufacturing,TechnicalBomCostingInputs completeInputs,TechnicalDataTaskRepository tasks,
      TechnicalDataInputPreviewService inputChecks,TechnicalDataManufacturingBomSource manufacturingNodes,
      TechnicalDataPackageSourceCheck packagingSources, TechnicalDataProductMaterialCheck productMaterials) {
    this.productMaterials = productMaterials;
    this.contexts=contexts;this.u9=u9;this.monthly=monthly;this.absence=absence;this.references=references;
    this.validation=validation;this.saved=saved;this.reads=reads;this.drawings=drawings;this.effective=effective;
    this.settlement=settlement;this.json=json;
    this.costingSources=costingSources;this.materialInputs=materialInputs;this.contributions=contributions;
    this.manufacturing=manufacturing;this.completeInputs=completeInputs;this.tasks=tasks;
    this.inputChecks=inputChecks;this.manufacturingNodes=manufacturingNodes;
    this.packagingSources=packagingSources;
  }
  public record Issue(String path,String code,String message) {}
  public record Result(Identity identity,State state,String source,String sourceRevision,
      QuoteEffectiveBomResponse effectiveBom,List<BomCostingRow> settlementRows,List<TechnicalBomContent.Node> confirmed,
      List<Issue> issues,@com.fasterxml.jackson.annotation.JsonIgnore TechnicalBomCalculationInput calculation) {
    public Result { settlementRows=List.copyOf(settlementRows);confirmed=List.copyOf(confirmed);issues=List.copyOf(issues); }

    @com.fasterxml.jackson.annotation.JsonProperty("scrapGaps")
    public List<com.sanhua.marketingcost.service.settlement.BomScrapMappingGap> scrapGaps() {
      return calculation == null || calculation.completeBom() == null
          ? List.of() : calculation.settlement().missingScrapMappings();
    }
  }

  @Transactional(readOnly=true,propagation=org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  public Result preview(Long itemId,TechnicalDataPreviewRequest request,TechnicalDataActor actor) {
    var scope=contexts.read(itemId,request,actor);
    return preview(scope,request,actor,inputChecks.inspect(scope,request,actor));
  }

  @Transactional(readOnly=true,propagation=org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  public Result preview(TechnicalDataPreviewContext.Context scope,TechnicalDataPreviewRequest request,
      TechnicalDataActor actor,TechnicalDataInputPreviewService.Current current) {
    TechnicalDataPreviewInputCheck.validate(request.inputs(),scope.target().product());
    var result=inspect(scope,request,actor,current);
    if (request.expectedSourceRevision()!=null && !request.expectedSourceRevision().equals(result.sourceRevision()))
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT,"当前BOM依据已变化，请重新检查");
    return result;
  }

  private Result inspect(TechnicalDataPreviewContext.Context scope,TechnicalDataPreviewRequest request,TechnicalDataActor actor,
      TechnicalDataInputPreviewService.Current current) {
    var c=scope.target().context();
    var issues=new ArrayList<Issue>();
    var confirmed=new ArrayList<TechnicalBomContent.Node>();
    List<BomRawHierarchy> rows;
    String source;
    TechnicalBomContent complete=null;
    Set<Long> deferredRawParents = Set.of();
    List<com.sanhua.marketingcost.entity.QuoteBomSupplementDetail> drawingDetails=List.of();
    var currentMake=current.manufacturing()!=null && current.manufacturing().issues().isEmpty()?current.manufacturing():null;
    var changedMaterials=java.util.EnumSet.noneOf(TechnicalDataModuleType.class);
    if (request.inputs()!=null) {
      changedMaterials.addAll(request.inputs().supplied());
      if (current.solder()!=null && TechnicalVacuumPower.ONLY.equals(current.solder().content().entryMode()))
        changedMaterials.remove(TechnicalDataModuleType.SOLDER);
    }
    var purchase = compressors == null ? null : compressors.resolve(c);
    if (purchase != null) {
      return new Result(scope.identity(), State.AVAILABLE, com.sanhua.marketingcost.service.costing.QuoteItemOem.COMPRESSOR,
          purchase.fingerprint(), null, List.of(), List.of(), List.of(), null);
    }
    var original=u9.preview(c);
    if (original==null || original.status()!=CurrentU9BomResult.Status.AVAILABLE
        && original.status()!=CurrentU9BomResult.Status.NOT_FOUND)
      return result(scope,State.ERROR,"U9",null,List.of(),confirmed,List.of(new Issue(null,"U9_READ_FAILED",
          original==null?"U9查询未返回结论":original.message())));
    if (original.status()==CurrentU9BomResult.Status.AVAILABLE) {
      source="U9";
      rows=original.monthlySnapshotId()!=null?monthly.load(original.monthlySnapshotId())
          :monthly.readU9(c,original.syncBatchId(),original.subtreeRootId());
    } else if (request.inputs()!=null && (request.inputs().bom()!=null || request.inputs().bomReference()!=null)) {
      var missing=absence.read(c);
      if (!missing.allowsEntry())
        return result(scope,State.WAITING,"CURRENT_INPUT",null,List.of(),confirmed,List.of(new Issue(null,"BOM_SOURCE_NOT_ABSENT",missing.message())));
      TechnicalBomContent.Reference reference = null;
      TechnicalBomValidation.Result checked;
      if (request.inputs().bomReference() != null) {
        var selected = references.previewInput(scope.target(), request.inputs().bomReference(), scope.identity().productId(), actor);
        reference = selected.reference();
        source = "REFERENCE";
        checked = validation.validateReference(c, scope.target().product(), selected);
      } else {
        source = "UPLOAD";
        checked = validation.validate(c, scope.target().product(), scope.target().product(), request.inputs().bom(), Map.of());
      }
      confirmed.addAll(checked.nodes());
      for(var issue:checked.issues()) issues.add(new Issue(Objects.toString(issue.lineNo(),null),issue.field(),issue.message()));
      if (checked.nodes().isEmpty()) return result(scope,State.WAITING,source,null,List.of(),confirmed,issues);
      var bom=new TechnicalBomContent(1,source,new TechnicalBomContent.Scope(c.oaFormItemId(),c.oaNo(),c.accountingMonth(),
          c.businessUnitType(),c.priceOrgCode(),c.materialOrganizationCode(),c.productCode()),scope.target().product(),
          checked.nodes(),reference,null,missing.evidence(),c.scanAt());
      complete=bom;
      rows=TechnicalBomPreparationSource.rows(bom,0L,"TB:PREVIEW",c.scanAt());
    } else {
      var savedBom=saved.forInspection(c);
      if (savedBom!=null) {
        Long visible=reads.version(savedBom.product(),savedBom.module(),actor,null);
        if (!Objects.equals(visible,savedBom.version().getId()))
          return result(scope,State.WAITING,"TECHNICAL",null,List.of(),confirmed,List.of(new Issue(null,"PRIVATE_DRAFT","原办理人资料尚未提交，不能读取其私有草稿")));
        source=savedBom.bom().entryMode();confirmed.addAll(savedBom.bom().nodes());
        complete=savedBom.bom();
        if (!complete.ready()) {
          for (var node : complete.nodes()) if (node.pending() != null)
            issues.add(new Issue(node.input().hierarchy(),node.pending().kind(),
                node.input().hierarchy() + " " + node.input().name() + "，" + node.pending().message()));
          return result(scope, State.WAITING, source, null, List.of(), confirmed, issues);
        }
        rows=TechnicalBomPreparationSource.rows(savedBom.bom(),savedBom.version().getId(),"TB:PREVIEW",c.scanAt());
      } else {
        source="GALLERY";
        rows=List.of();
      }
    }
    var selected=costingSources.previewPreparationSources(c.oaFormItemId(),c.accountingMonth(),
        complete==null?Set.of("PACKAGE","SOLDER","MANUFACTURING","DRAWING_BOM"):Set.of("PACKAGE","SOLDER"));
    boolean separate = selected.publicFacts().stream().noneMatch(f -> "OEM_SOLDER_EXCLUDED".equals(f.reasonCode()));
    var completeSolder = separate && complete != null ? productMaterials.completeSolder(c, complete, "CURRENT_BOM") : null;
    boolean hasComplete = complete != null;
    selected.issues().stream().filter(issue -> !"SOLDER".equals(issue.moduleType()) || !hasComplete
        || completeSolder != null && completeSolder.availability() != TechnicalDataAvailability.AVAILABLE)
        .filter(issue->!changedMaterials.contains(TechnicalDataModuleType.valueOf(issue.moduleType())))
        .forEach(issue->issues.add(new Issue(issue.moduleType(),issue.code(),issue.message())));
    var visible=new LinkedHashMap<String,TechnicalDataCostingSources.Source>();
    selected.sources().forEach((type,value)-> {
      if(changedMaterials.contains(TechnicalDataModuleType.valueOf(type))) return;
      var module=tasks.findModules(value.product().getId()).stream().filter(m->type.equals(m.getModuleType())).findFirst().orElse(null);
      // 汇总生效版可合并不同次提交。访问权限按本板块归属的提交版本核对。
      if (module != null && value.moduleVersionId() != null
          && Objects.equals(reads.version(value.product(), module, actor, null), value.moduleVersionId())) {
        // 随 BOM 提供的包装没有独立包装表，按下方当前树判断包装是否齐全。
        if ("PACKAGE".equals(type) && TechnicalBomModuleCoverage.covered(module)) return;
        visible.put(type, value);
      } else {
        issues.add(new Issue(type, "PRIVATE_DRAFT", "原办理人资料尚未提交，不能读取其私有草稿"));
      }
    });
    if ("GALLERY".equals(source)) {
      var savedMake=visible.get("MANUFACTURING");
      var drawing=currentMake==null && savedMake!=null
          ? drawings.previewSavedManufacturing(c.oaFormItemId(),c.accountingMonth(),c.businessUnitType(),c.priceOrgCode(),
              context -> manufacturingNodes.preview(context,savedMake))
          : drawings.previewRows(c.oaFormItemId(),c.accountingMonth(),c.businessUnitType(),c.priceOrgCode(),
              currentMake==null?null:manufacturingNodes.preview(currentMake.context(),currentMake.content(),0L));
      rows=drawing.rows();
      drawingDetails=drawing.details();
      deferredRawParents = drawing.deferredRawParents();
      drawing.issues().forEach(issue->issues.add(new Issue(issue.sourceSequence(),issue.code(),issue.message())));
    }
    if (rows.isEmpty()) {
      if(issues.isEmpty()) issues.add(new Issue(null,"BOM_NOT_READY","当前BOM尚未确认或下级未齐，请先核实已有明细"));
      return result(scope,State.WAITING,source,null,List.of(),confirmed,issues);
    }
    var savedInputs=materialInputs.bomInputs(visible);
    var currentMaterials=new ArrayList<>(savedInputs.items());
    var packageFact=packagingSources.checkRows(c,rows,"CURRENT_BOM:"+json.dataFingerprint(rows.stream()
        .map(row->Arrays.asList(row.getMaterialCode(),row.getParentCode(),row.getPath(),row.getQtyPerParent(),row.getPriceOrgCode())).toList()));
    boolean existingPackage=packageFact.availability()==TechnicalDataAvailability.AVAILABLE;
    var applicable=new HashSet<TechnicalDataModuleType>();
    if(!existingPackage) applicable.add(TechnicalDataModuleType.PACKAGE);
    if(complete==null && !"U9".equals(source)) applicable.add(TechnicalDataModuleType.MANUFACTURING);
    var solderFact = !separate ? null : completeSolder != null ? completeSolder
        : productMaterials.solderFromRows(c, rows, packageFact.sourceReference());
    if(solderFact != null && solderFact.availability()==TechnicalDataAvailability.MISSING)
      applicable.add(TechnicalDataModuleType.SOLDER);
    else currentMaterials.removeIf(line -> "SOLDER".equals(line.moduleType()));
    current.modules().stream().filter(module->applicable.contains(module.type()) && module.state()!=State.INPUT_COMPLETE)
        .forEach(module->issues.add(new Issue(module.type().name(),module.reasonCode(),module.message())));
    if(existingPackage) currentMaterials.removeIf(line->"PACKAGE".equals(line.moduleType()));
    var directPackage=existingPackage ? null : savedInputs.directPackageAmount();
    if(!existingPackage && current.packaging()!=null && current.packaging().issues().isEmpty()) {
      var packaging=current.packaging().content();
      currentMaterials.removeIf(line -> "PACKAGE".equals(line.moduleType()));
      directPackage=TechnicalDataPackageRules.isDirectAmount(packaging) ? packaging.directAmount() : null;
      currentMaterials.addAll(materialInputs.packageMaterials(packaging,current.packaging().items(),0L));
    }
    if(applicable.contains(TechnicalDataModuleType.SOLDER) && current.solder()!=null && current.solder().issues().isEmpty())
      currentMaterials.addAll(materialInputs.solderMaterials(current.solder().content(),0L));
    rows=contributions.merge(rows,new TechnicalBomContributions.Inputs(currentMaterials,directPackage));
    Map<String,TechnicalManufacturingInputs.Input> manufacture;
    if (complete!=null) manufacture=new LinkedHashMap<>(completeInputs.read(complete,0L));
    else if (!drawingDetails.isEmpty() && visible.containsKey("MANUFACTURING"))
      manufacture=new LinkedHashMap<>(manufacturing.previewInputs(c.oaFormItemId(),c.accountingMonth(),visible,drawingDetails,deferredRawParents));
    else manufacture=new LinkedHashMap<>(manufacturing.byParentPath(c.oaFormItemId(),c.accountingMonth(),visible));
    if(currentMake!=null && !drawingDetails.isEmpty()) manufacture.putAll(manufacturing.previewInputs(currentMake.content(),0L,drawingDetails,deferredRawParents));
    // Temporary identities stay in this request. Database identities are retained for real source evidence.
    long temporary=-1;
    for(var row:rows) if(row.getId()==null) row.setId(temporary--);
    var built=effective.previewInput(c,rows);
    for(var issue:built.response().blockIssues()) issues.add(new Issue(issue.sourcePath(),issue.issueCode(),issue.message()));
    if (built.variant()==null) return result(scope,State.WAITING,source,built.response(),List.of(),confirmed,issues);
    try {
      var priced=settlement.previewInput(c,built,manufacture);
      priced.inputIssues().forEach(warning->issues.add(new Issue(null,"SETTLEMENT_NOT_READY",warning)));
      var materialFacts = new ArrayList<TechnicalDataSourceFact>();
      materialFacts.add(packageFact);
      if (solderFact != null) materialFacts.add(solderFact);
      if (complete != null && separate) materialFacts.add(productMaterials.auxiliary(c, complete));
      return result(scope,issues.isEmpty()?State.AVAILABLE:State.WAITING,source,built.response(),priced.rows(),confirmed,issues,
          new TechnicalBomCalculationInput(c,built,priced,manufacture,complete,List.copyOf(materialFacts)));
    } catch (IllegalArgumentException|IllegalStateException error) {
      issues.add(new Issue(null,"SETTLEMENT_NOT_READY",Objects.toString(error.getMessage(),"结算条件尚未齐全")));
      return result(scope,State.WAITING,source,built.response(),List.of(),confirmed,issues);
    }
  }
  private Result result(TechnicalDataPreviewContext.Context context,State state,String source,QuoteEffectiveBomResponse effective,
      List<BomCostingRow> rows,List<TechnicalBomContent.Node> confirmed,List<Issue> issues) {
    return result(context,state,source,effective,rows,confirmed,issues,null);
  }
  private Result result(TechnicalDataPreviewContext.Context context,State state,String source,QuoteEffectiveBomResponse effective,
      List<BomCostingRow> rows,List<TechnicalBomContent.Node> confirmed,List<Issue> issues,TechnicalBomCalculationInput calculation) {
    var settlementBasis=rows.stream().map(row->Arrays.asList(row.getMaterialCode(),row.getPath(),
        row.getQtyPerParent(),row.getQtyPerTop(),row.getUnit(),row.getShapeAttr(),row.getSettlementRowType(),
        row.getMatchedSettlementRuleId(),row.getCurrentSubRefs())).toList();
    String revision=json.dataFingerprint(Arrays.asList(context.identity(),source,effective,confirmed,issues,settlementBasis));
    return new Result(context.identity(),state,source,revision,effective,rows,confirmed,issues,calculation);
  }
}
