package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalBomSaveRequest;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Complete BOM editing belongs to the existing DRAWING_BOM assignment, with independent content. */
@Service
public class TechnicalBomApplicationService {
  private final TechnicalBomModuleCoverage coverage;
  private final QuoteTechnicalDataRepository repository;
  private final TechnicalDataTaskRepository tasks;
  private final TechnicalDataReadPolicy reads;
  private final TechnicalDataSharedModules shared;
  private final TechnicalDataVersionContentCodec content;
  private final TechnicalDataSourceSnapshotFactory snapshots;
  private final TechnicalBomContextQuery contexts;
  private final TechnicalBomAbsenceQuery absence;
  private final TechnicalBomReferenceQuery references;
  private final TechnicalBomValidation validation;
  private final TechnicalBomWorkbook workbooks;
  private final TechnicalBomManufacturing manufacturing;
  private final TechnicalNetWeights netWeights;
  private final TechnicalBomUploadResolver uploads;
  private final TechnicalDataAttachmentLifecycle files;
  private final OaMessageCodec json;
  public TechnicalBomApplicationService(QuoteTechnicalDataRepository repository, TechnicalDataTaskRepository tasks,
      TechnicalDataReadPolicy reads, TechnicalDataSharedModules shared, TechnicalDataVersionContentCodec content,
      TechnicalDataSourceSnapshotFactory snapshots, TechnicalBomContextQuery contexts, TechnicalBomAbsenceQuery absence,
      TechnicalBomReferenceQuery references, TechnicalBomValidation validation, TechnicalBomWorkbook workbooks,
      TechnicalDataAttachmentLifecycle files, OaMessageCodec json, TechnicalBomModuleCoverage coverage,
      TechnicalBomUploadResolver uploads, TechnicalBomManufacturing manufacturing, TechnicalNetWeights netWeights) {
    this.netWeights = netWeights;
    this.manufacturing = manufacturing;
    this.uploads = uploads;
    this.coverage = coverage;
    this.repository=repository; this.tasks=tasks; this.reads=reads; this.shared=shared; this.content=content;
    this.snapshots=snapshots; this.contexts=contexts; this.absence=absence; this.references=references;
    this.validation=validation; this.workbooks=workbooks; this.files=files; this.json=json;
  }
  public record Response(Long productId, Integer rowVersion, Long versionId, boolean editable, boolean historical,
      TechnicalBomRows.Product target, TechnicalBomAbsenceQuery.Result source, TechnicalBomContent bom,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
      Map<String, BigDecimal> adoptedNetWeightsG) {}
  public record Preview(TechnicalBomRows.Product product, List<TechnicalBomRows.Row> rows,
      TechnicalBomContent.Reference reference, TechnicalBomContent.Upload upload, List<TechnicalBomRows.Issue> issues) {}

  @Transactional(readOnly=true)
  public Response read(Long productId, Long versionId, TechnicalDataActor actor) {
    var scope=scope(productId, actor, null);
    Long selected=reads.readVersion(scope.product(), scope.module(), actor, versionId);
    var version=selected==null?null:repository.findVersion(selected).orElseThrow(()->invalid("BOM版本不存在"));
    if(version!=null&&!Objects.equals(version.getProductId(),productId)) throw forbidden("BOM版本不属于本产品");
    var target=contexts.read(scope.task(),scope.product());
    boolean historical=versionId!=null||version!=null&&!"DRAFT".equals(version.getVersionStatus());
    var saved=content.technicalBom(version);
    var source=historical?new TechnicalBomAbsenceQuery.Result(saved==null?"GALLERY":"TECHNICAL", null, "显示本次提交保存的BOM资料")
        :absence.read(target.context());
    return new Response(productId,scope.product().getRowVersion(),selected,!historical&&editable(scope,actor)&&source.allowsEntry(),
        historical,target.product(),source,saved, historical || saved == null ? Map.of()
            : netWeights.adoptedGrams(scope.task(), saved.nodes().stream()
                .filter(n -> "制造件".equals(n.input().attribute()))
                .map(TechnicalBomContent.Node::resolvedMaterialCode).toList()));
  }
  @Transactional(readOnly=true)
  public List<TechnicalBomReferenceQuery.Candidate> search(Long productId,String keyword,TechnicalDataActor actor) {
    var scope=scope(productId,actor,null);
    return references.search(contexts.read(scope.task(),scope.product()).context(),keyword);
  }
  @Transactional(readOnly=true)
  public List<TechnicalBomReferenceQuery.Candidate> searchReplacement(Long productId, String keyword, TechnicalDataActor actor) {
    var scope=scope(productId,actor,null); requireEditable(scope,actor);
    var target=contexts.read(scope.task(),scope.product()); requireAbsent(target.context());
    return references.searchReplacement(target.context(),keyword);
  }
  @Transactional(readOnly=true)
  public List<TechnicalBomReferenceQuery.Candidate> searchReplacementForQuote(
      Long itemId, String accountingMonth, String keyword, TechnicalDataActor actor) {
    return references.searchReplacement(contexts.readQuote(itemId,accountingMonth,actor).context(),keyword);
  }
  @Transactional(readOnly=true)
  public Preview reference(Long productId,String code,TechnicalDataActor actor) {
    var scope=scope(productId,actor,null); requireEditable(scope,actor);
    var target=contexts.read(scope.task(),scope.product()); requireAbsent(target.context());
    return referencePreview(target, code);
  }
  @Transactional(readOnly=true)
  public Response sourceForQuote(Long itemId, String accountingMonth, TechnicalDataActor actor) {
    var target = contexts.readPreview(itemId, accountingMonth, actor);
    return new Response(null, null, null, false, false, target.product(), absence.read(target.context()), null, Map.of());
  }
  @Transactional(readOnly=true)
  public List<TechnicalBomReferenceQuery.Candidate> searchForQuote(Long itemId, String accountingMonth, String keyword, TechnicalDataActor actor) {
    return references.search(contexts.readQuote(itemId, accountingMonth, actor).context(), keyword);
  }
  @Transactional(readOnly=true)
  public Preview referenceForQuote(Long itemId, String accountingMonth, String code, TechnicalDataActor actor) {
    return referencePreview(contexts.readQuote(itemId, accountingMonth, actor), code);
  }
  @Transactional(readOnly=true)
  public Preview checkReferenceForQuote(Long itemId, String accountingMonth, TechnicalBomSaveRequest request, TechnicalDataActor actor) {
    return checkReference(contexts.readQuote(itemId, accountingMonth, actor), request);
  }
  @Transactional(readOnly=true)
  public Preview checkReference(Long productId, TechnicalBomSaveRequest request, TechnicalDataActor actor) {
    var scope=scope(productId,actor,null); requireEditable(scope,actor);
    var target=contexts.read(scope.task(),scope.product()); requireAbsent(target.context());
    return checkReference(target, request);
  }
  private Preview checkReference(TechnicalBomContextQuery.Target target, TechnicalBomSaveRequest request) {
    if (request == null || !"REFERENCE".equals(request.getEntryMode()) || !request.getUnknownFields().isEmpty())
      throw invalid("参考BOM检查请求不完整或含不支持的字段");
    var input = referenceInput(target, request, true);
    var checked = validation.validate(target.context(), target.product(), target.product(), input.rows(), input.lines(), true);
    return new Preview(target.product(), input.rows(), input.reference(), null, checked.issues());
  }
  @Transactional(readOnly=true)
  public Preview previewUploadForQuote(Long itemId, String accountingMonth, String fileName, byte[] bytes, TechnicalDataActor actor) {
    var parsed = checkedUpload(contexts.readQuote(itemId, accountingMonth, actor), fileName, bytes);
    var upload = parsed.issues().isEmpty()
        ? new TechnicalBomContent.Upload(fileName, TechnicalDataAttachmentStore.sha256(bytes), bytes.length, TechnicalBomWorkbook.ENTRY) : null;
    return new Preview(parsed.product(), parsed.rows(), null, upload, parsed.issues());
  }
  @Transactional(readOnly=true)
  public TechnicalDataAttachmentStore.StoredFile templateForQuote(Long itemId, String accountingMonth, String code, TechnicalDataActor actor) {
    return referenceTemplate(contexts.readQuote(itemId, accountingMonth, actor), code);
  }
  private Preview referencePreview(TechnicalBomContextQuery.Target target, String code) {
    var source=references.read(target.context(),code);
    var checked=validation.validate(target.context(),target.product(),target.product(),source.rows(),source.sourceLines());
    return new Preview(target.product(),source.rows(),source.evidence(),null,checked.issues());
  }
  @Transactional(readOnly=true)
  public TechnicalDataAttachmentStore.StoredFile template(Long productId,String exampleCode,TechnicalDataActor actor) {
    var scope=scope(productId,actor,null);
    return referenceTemplate(contexts.read(scope.task(),scope.product()), exampleCode);
  }
  private TechnicalDataAttachmentStore.StoredFile referenceTemplate(TechnicalBomContextQuery.Target target, String code) {
    if (TechnicalBomRows.blank(code)) {
      var bytes = workbooks.blankTemplate();
      return new TechnicalDataAttachmentStore.StoredFile("BOM填写模板.xlsx", TechnicalDataAttachmentStore.sha256(bytes), bytes);
    }
    var source=references.read(target.context(),code);
    return new TechnicalDataAttachmentStore.StoredFile("BOM填写模板.xlsx",source.evidence().fingerprint(),workbooks.template(source.product(),source.rows(),source.evidence()));
  }
  @Transactional(readOnly=true)
  public Preview preview(Long productId,String fileName,byte[] bytes,TechnicalDataActor actor) {
    var scope=scope(productId,actor,null); requireEditable(scope,actor);
    var target=contexts.read(scope.task(),scope.product()); requireAbsent(target.context());
    var parsed=checkedUpload(target,fileName,bytes);
    TechnicalBomContent.Upload upload=null;
    if(parsed.issues().isEmpty()) { var stored=files.stage(productId,actor.userId(),fileName,bytes); upload=new TechnicalBomContent.Upload(stored.fileName(),stored.sha256(),stored.bytes().length,TechnicalBomWorkbook.ENTRY); }
    return new Preview(parsed.product(),parsed.rows(),null,upload,parsed.issues());
  }
  private Preview checkedUpload(TechnicalBomContextQuery.Target target, String fileName, byte[] bytes) {
    var parsed=workbooks.parse(fileName,bytes);
    if (!parsed.issues().isEmpty()) return new Preview(target.product(), parsed.rows(), null, null, parsed.issues());
    var nodes = uploads.resolve(target.context(), parsed.rows(), Map.of());
    return new Preview(target.product(), nodes.stream().map(TechnicalBomContent.Node::input).toList(), null, null, List.of());
  }
  @Transactional(readOnly=true)
  public TechnicalDataAttachmentStore.StoredFile file(Long productId,Long versionId,TechnicalDataActor actor) {
    var response=read(productId,versionId,actor);
    if(response.bom()==null||response.bom().upload()==null) throw invalid("此版本没有上传BOM原表");
    return files.read(productId,response.bom().upload().sha256());
  }
  @Transactional
  public Response save(Long productId,TechnicalBomSaveRequest request,TechnicalDataActor actor) {
    if(request==null||request.getExpectedVersion()==null||request.getExpectedVersion()<0||!request.getUnknownFields().isEmpty()
        ||!Set.of("REFERENCE","UPLOAD").contains(Objects.toString(request.getEntryMode(),""))) throw invalid("BOM保存请求不完整或含不支持的字段");
    var scope=scope(productId,actor,request.getExpectedVersion()); requireEditable(scope,actor); shared.requireOwnership(productId,"DRAWING_BOM");
    var target=contexts.read(scope.task(),scope.product()); var missing=requireAbsent(target.context());
    var bom=prepare(scope.product().getId(),target,missing,request);
    var now=LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    var draft=draft(scope.product(),actor,now);
    if(content.drawingBom(draft)!=null) throw invalid("当前草稿已有图库明细，不能用完整技术BOM覆盖图库来源");
    var previous = content.technicalBom(draft);
    bom = manufacturing.attach(scope.task(), scope.product(), draft.getId(), target.context(), bom, previous, request.getMaterials(), actor);
    if (previous != null && content.sameSourceEvidence(previous.inputBasis(), bom.inputBasis())) bom = previous;
    draft.setTechnicalBomJson(content.technicalBomJson(bom)); draft.setUpdatedBy(actor.userId());
    if(repository.updateDraftVersion(draft,draft.getRowVersion(),now)!=1) throw conflict("BOM草稿已变化，请刷新后保存");
    var module=scope.module(); module.setEntryMode(bom.entryMode()); module.setCurrentVersionId(draft.getId()); module.setModuleStatus(bom.ready() ? "READY" : "EDITING");
    module.setReferenceSourceType("TECH_"+bom.entryMode()); module.setReferenceSourceId(bom.reference()!=null?bom.reference().productCode():bom.upload().sha256());
    module.setReferenceSourceVersion(bom.reference()!=null?String.join(",",bom.reference().versions()):bom.upload().sha256());
    module.setReferenceFingerprint(json.dataFingerprint(bom.inputBasis())); module.setReferenceSnapshotJson(content.technicalBomJson(bom)); module.setReferencedAt(now);
    module.setLastValidationCode(bom.ready() ? "TECH_BOM_VERIFIED" : "TECH_BOM_INCOMPLETE");
    module.setLastValidationMessage(bom.ready() ? "BOM 已保存" : "BOM 已保存，还有 " + bom.pendingMessages().size() + " 个零件待处理");
    if(repository.updateModule(module,module.getRowVersion(),now)!=1) throw conflict("BOM模块已变化，请刷新后保存");
    coverage.saved(draft, bom, now);
    if (previous != null && previous.upload() != null
        && (bom.upload() == null || !Objects.equals(previous.upload().sha256(), bom.upload().sha256())))
      files.retireAfterCommit(productId, previous.upload().sha256(), actor.userId());
    scope.product().setCurrentEditVersionId(draft.getId()); scope.product().setProductStatus("EDITING");
    if(repository.updateProductPointers(scope.product(),request.getExpectedVersion(),now)!=1) throw conflict("产品资料已变化，请刷新后保存");
    repository.markTaskInProgress(scope.task().getId(),actor.userId(),now);
    return read(productId,null,actor);
  }
  private TechnicalBomContent prepare(Long productId,TechnicalBomContextQuery.Target target,TechnicalBomAbsenceQuery.Result missing,TechnicalBomSaveRequest request) {
    return prepare(productId, target, missing, request, null);
  }

  private TechnicalBomContent prepare(Long productId, TechnicalBomContextQuery.Target target,
      TechnicalBomAbsenceQuery.Result missing, TechnicalBomSaveRequest request, TechnicalBomReferenceQuery.Result currentReference) {
    var product = target.product();
    List<TechnicalBomContent.Node> nodes;
    TechnicalBomContent.Reference reference = null;
    TechnicalBomContent.Upload upload = null;
    if("REFERENCE".equals(request.getEntryMode())) {
      var input = currentReference == null ? referenceInput(target, request, false)
          : referenceRows(target, request, false, currentReference);
      if (request.getSelections() != null) throw invalid("参考 BOM 请使用换件操作");
      reference = input.reference();
      var checked = validation.validate(target.context(), product, product, input.rows(), input.lines(), true);
      requireValid(checked.issues());
      nodes = checked.nodes();
    } else {
      if(request.getReferenceCode()!=null||request.getReferenceFingerprint()!=null||request.getQuantities()!=null||request.getReplacements()!=null) throw invalid("上传BOM请修改原表后重新上传，不接受客户端改写解析行");
      var stored=files.read(productId,request.getFileSha256()); var parsed=workbooks.parse(stored.fileName(),stored.bytes());
      requireValid(parsed.issues());
      nodes = uploads.resolve(target.context(), parsed.rows(), request.getSelections());
      upload=new TechnicalBomContent.Upload(stored.fileName(),stored.sha256(),stored.bytes().length,TechnicalBomWorkbook.ENTRY);
    }
    var c=target.context();
    return new TechnicalBomContent(2,request.getEntryMode(),new TechnicalBomContent.Scope(c.oaFormItemId(),c.oaNo(),c.accountingMonth(),c.businessUnitType(),
        c.priceOrgCode(),c.materialOrganizationCode(),c.productCode()),product,nodes,reference,upload,missing.evidence(),LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE),request.getReplacements());
  }
  record ReferenceInput(List<TechnicalBomRows.Row> rows, TechnicalBomContent.Reference reference,
      Map<String,TechnicalBomContent.ReferenceLine> lines) {}
  ReferenceInput referenceInput(TechnicalBomContextQuery.Target target, TechnicalBomSaveRequest request, boolean preview) {
    if (request == null || !"REFERENCE".equals(request.getEntryMode()) || !request.getUnknownFields().isEmpty())
      throw invalid("参考BOM请求不完整或含不支持的字段");
    if (request.getFileSha256()!=null) throw invalid("参考BOM不能带上传文件");
    var source=references.read(target.context(),request.getReferenceCode());
    if (!Objects.equals(source.evidence().fingerprint(),request.getReferenceFingerprint()))
      throw conflict("参考BOM已变化，请重新选择并核对用量");
    return referenceRows(target, request, preview, source);
  }

  private ReferenceInput referenceRows(TechnicalBomContextQuery.Target target, TechnicalBomSaveRequest request,
      boolean preview, TechnicalBomReferenceQuery.Result source) {
    var rows=new LinkedHashMap<String,TechnicalBomRows.Row>();
    source.rows().forEach(row -> rows.put(row.hierarchy(), row));
    var lines=new LinkedHashMap<>(source.sourceLines());
    var replacements=request.getReplacements();
    if (replacements!=null) {
      if (replacements.size()>TechnicalBomRows.MAX_ROWS || replacements.keySet().stream().anyMatch(Objects::isNull))
        throw invalid("参考BOM替换节点无效");
      for (String key : replacements.keySet().stream().sorted().toList()) {
        var original=rows.get(key);
        if (original==null) throw invalid("参考BOM替换节点不存在："+key);
        if (Objects.equals(original.materialCode(), replacements.get(key))) continue;
        var replacement=references.replacement(target.context(), original, replacements.get(key));
        String prefix=key+".";
        rows.keySet().removeIf(path -> path.startsWith(prefix));
        lines.keySet().removeIf(path -> path.equals(key)||path.startsWith(prefix));
        rows.put(key,replacement.row());
        for (var child : replacement.children()) {
          String path=prefix+child.hierarchy();
          rows.put(path,withQuantity(child,path,child.lineNo(),child.quantity()));
          lines.put(path,replacement.lines().get(child.hierarchy()));
        }
        if (rows.size()>TechnicalBomRows.MAX_ROWS) throw invalid("替换后BOM子件不能超过5000行");
      }
    }
    var quantities=request.getQuantities();
    if (quantities==null || !rows.keySet().containsAll(quantities.keySet())
        || !preview && !quantities.keySet().equals(rows.keySet()))
      throw invalid("参考BOM节点不完整，请重新核对替换物料和用量");
    var ordered=new java.util.ArrayList<TechnicalBomRows.Row>();
    // A parent always sorts before its descendants; keep original row order for untouched drafts.
    var keys=replacements==null||replacements.isEmpty()?rows.keySet().stream():rows.keySet().stream().sorted(TechnicalBomApplicationService::compareTreePaths);
    keys.forEach(key -> {
      var row=rows.get(key);
      ordered.add(withQuantity(row,key,replacements==null||replacements.isEmpty()?row.lineNo():ordered.size()+2,
          quantities.getOrDefault(key,row.quantity())));
    });
    return new ReferenceInput(List.copyOf(ordered),source.evidence(),lines);
  }

  private static int compareTreePaths(String left, String right) {
    var a=left.split("\\.");
    var b=right.split("\\.");
    for (int index=0; index<Math.min(a.length,b.length); index++) {
      int compared=Integer.compare(a[index].length(),b[index].length());
      if (compared==0) compared=a[index].compareTo(b[index]);
      if (compared!=0) return compared;
    }
    return Integer.compare(a.length,b.length);
  }

  private static TechnicalBomRows.Row withQuantity(TechnicalBomRows.Row row, String hierarchy, int line, BigDecimal quantity) {
    return new TechnicalBomRows.Row(line,hierarchy,row.materialCode(),row.name(),row.model(),row.specification(),
        quantity,row.unit(),row.attribute(),row.material(),row.netWeight(),row.netWeightUnit());
  }
  public List<String> validateCurrent(QuoteTechProduct product,QuoteTechDataVersion version) {
    var bom=content.technicalBom(version); if(bom==null) return List.of("尚未保存完整BOM");
    if (!bom.ready()) return bom.pendingMessages();
    try {
      var task = repository.findTask(product.getTaskId()).orElseThrow();
      var target=contexts.read(task,product);
      var missing=requireAbsent(target.context());
      var request=new TechnicalBomSaveRequest(); request.setEntryMode(bom.entryMode());
      TechnicalBomReferenceQuery.Result reference = null;
      if(bom.reference()!=null) { reference = references.read(target.context(), bom.reference().productCode());
        var quantities=new LinkedHashMap<String,BigDecimal>(); bom.sourceNodes().forEach(row->quantities.put(row.input().hierarchy(),row.input().quantity())); request.setQuantities(quantities); request.setReplacements(bom.replacements()); }
      if (bom.upload() != null) {
        request.setFileSha256(bom.upload().sha256());
        request.setSelections(bom.selections());
      }
      var current=prepare(product.getId(),target,missing,request,reference);
      current = manufacturing.attach(task, product, version.getId(), target.context(), current, bom, null, null);
      if (!current.ready()) return current.pendingMessages();
      var savedNodes = reference == null ? bom.nodes() : referenceBusinessNodes(bom.nodes());
      var currentNodes = reference == null ? current.nodes() : referenceBusinessNodes(current.nodes());
      if(!content.sameSourceEvidence(bom.scope(),current.scope())||!content.sameSourceEvidence(savedNodes,currentNodes)
          ||!content.sameSourceEvidence(bom.product(),current.product())) return List.of("完整BOM物料或当前产品依据已变化，请重新检查并保存");
      return List.of();
    } catch(RuntimeException error) { return List.of(Objects.toString(error.getMessage(),"完整BOM检查失败")); }
  }

  private List<TechnicalBomContent.Node> referenceBusinessNodes(List<TechnicalBomContent.Node> nodes) {
    return nodes.stream().map(node -> {
      var row = node.input();
      var reference = node.reference();
      var identity = new TechnicalBomRows.Row(0, row.hierarchy(), row.materialCode(), null,
          row.model(), row.specification(), row.quantity(), row.unit(), row.attribute(), row.material(),
          row.netWeight(), row.netWeightUnit());
      var relation = reference == null ? null : new TechnicalBomContent.ReferenceLine(null, null, reference.sourcePath(),
          null, null, null, reference.originalQuantityPerParent(), reference.priceOrgCode(), reference.materialOrgCode());
      return new TechnicalBomContent.Node(identity, node.resolvedMaterialCode(), node.categoryCode(), node.categoryName(),
          node.costElementCode(), node.purchasingUnit(), node.quantityPerParent(), node.quantityPerTop(), relation, node.pending(), node.selection(), node.rawMaterial());
    }).toList();
  }
  private TechnicalBomAbsenceQuery.Result requireAbsent(QuoteBomReadContext context) {
    var value=absence.read(context); if(!value.allowsEntry()) throw invalid(value.message()); return value;
  }
  private static void requireValid(List<TechnicalBomRows.Issue> issues) {
    if(!issues.isEmpty()) throw invalid(issues.stream().limit(20).map(row->(row.lineNo()==null?"":"第"+row.lineNo()+"行：")+row.message()).collect(java.util.stream.Collectors.joining("；")));
  }
  private Scope scope(Long productId,TechnicalDataActor actor,Integer expected) {
    var found=repository.findProduct(productId).orElseThrow(()->invalid("补录产品不存在"));
    var task=(expected==null?repository.findTask(found.getTaskId()):repository.lockTask(found.getTaskId())).orElseThrow();
    var product=expected==null?found:repository.lockProduct(productId).orElseThrow();
    if(expected!=null&&product.getCurrentEditVersionId()!=null) repository.lockVersion(product.getCurrentEditVersionId()).orElseThrow();
    var modules=expected==null?tasks.findModules(productId):repository.lockModules(productId);
    if(actor==null||!actor.canReadTask(task,modules)) throw forbidden("无权读取此补录产品");
    var module=modules.stream().filter(row->"DRAWING_BOM".equals(row.getModuleType())).findFirst().orElseThrow(()->invalid("产品没有BOM补录模块"));
    if(expected!=null&&!Objects.equals(product.getRowVersion(),expected)) throw conflict("资料已被其他会话修改，请刷新后重试");
    return new Scope(task,product,module);
  }
  private boolean editable(Scope scope,TechnicalDataActor actor) {
    return Integer.valueOf(2).equals(scope.product().getContentSchemaVersion())&&Integer.valueOf(1).equals(scope.product().getActiveFlag())
        &&"MISSING".equals(scope.module().getSourceAvailability())&&actor.canEditModule(scope.task(),scope.module());
  }
  private void requireEditable(Scope scope,TechnicalDataActor actor) { if(!editable(scope,actor)) throw forbidden("BOM补录未分派给本人、无需补录或已提交"); }
  private QuoteTechDataVersion draft(QuoteTechProduct product,TechnicalDataActor actor,LocalDateTime now) {
    if(product.getCurrentEditVersionId()!=null) {
      var draft=repository.lockVersion(product.getCurrentEditVersionId()).orElseThrow();
      if(!Objects.equals(draft.getProductId(),product.getId())||!"DRAFT".equals(draft.getVersionStatus())) throw conflict("当前版本不能覆盖"); return draft;
    }
    var draft=new QuoteTechDataVersion(); var profile=snapshots.readProfile(product.getSourceSnapshotJson());
    draft.setProductId(product.getId()); draft.setVersionNo(repository.maxVersionNo(product.getId())+1); draft.setVersionStatus("DRAFT");
    draft.setContentSchemaVersion(2); draft.setProductModel(profile.productModel()); draft.setNewProductFlag(Boolean.TRUE.equals(profile.newProduct())?1:0);
    draft.setPackageTotalAmount(BigDecimal.ZERO); draft.setAuxiliaryTotalAmount(BigDecimal.ZERO); draft.setSalaryTotalAmount(BigDecimal.ZERO);
    draft.setRowVersion(0); draft.setCreatedBy(actor.userId()); draft.setUpdatedBy(actor.userId()); draft.setCreatedAt(now); draft.setUpdatedAt(now);
    return repository.insertVersion(draft);
  }
  private record Scope(QuoteTechTask task,QuoteTechProduct product,QuoteTechModule module) {}
  private static TechnicalDataTaskException invalid(String message) { return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.INVALID_REQUEST,message); }
  private static TechnicalDataTaskException forbidden(String message) { return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.FORBIDDEN,message); }
  private static TechnicalDataTaskException conflict(String message) { return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT,message); }
}
