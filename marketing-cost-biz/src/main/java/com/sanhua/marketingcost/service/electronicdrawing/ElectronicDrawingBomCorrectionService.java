package com.sanhua.marketingcost.service.electronicdrawing;

import static com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingMaterialResolutionException.*;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.electronicdrawing.ElectronicDrawingBomCorrectionRequest;
import com.sanhua.marketingcost.dto.electronicdrawing.ElectronicDrawingMaterialResolutionResponse;
import com.sanhua.marketingcost.dto.electronicdrawing.ElectronicDrawingRecipeUsageRequest;
import com.sanhua.marketingcost.entity.BusinessChangeLog;
import com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.QuoteBomSupplementVersion;
import com.sanhua.marketingcost.mapper.BusinessChangeLogMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.QuoteBomPreparationRecordMapper;
import com.sanhua.marketingcost.mapper.QuoteBomSupplementVersionMapper;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 本单修订只生成新草稿；不覆盖图库原文、旧来源节点和已核算版本。 */
@Service
public class ElectronicDrawingBomCorrectionService {
  private final ElectronicDrawingWorkflowContextPort contexts;
  private final QuoteBomPreparationRecordMapper preparations;
  private final QuoteBomSupplementVersionMapper versions;
  private final ElectronicDrawingSourceNodeRepository nodes;
  private final MaterialMasterRawMapper materials;
  private final ElectronicDrawingActorProvider actors;
  private final ElectronicDrawingMaterialResolutionService resolutions;
  private final ObjectMapper json;
  private final BusinessChangeLogMapper changes;

  public ElectronicDrawingBomCorrectionService(
      ElectronicDrawingWorkflowContextPort contexts,
      QuoteBomPreparationRecordMapper preparations,
      QuoteBomSupplementVersionMapper versions,
      ElectronicDrawingSourceNodeRepository nodes,
      MaterialMasterRawMapper materials,
      ElectronicDrawingActorProvider actors,
      ElectronicDrawingMaterialResolutionService resolutions,
      ObjectMapper json,
      BusinessChangeLogMapper changes) {
    this.contexts = contexts;
    this.preparations = preparations;
    this.versions = versions;
    this.nodes = nodes;
    this.materials = materials;
    this.actors = actors;
    this.resolutions = resolutions;
    this.json = json;
    this.changes = changes;
  }

  @Transactional
  public ElectronicDrawingMaterialResolutionResponse save(
      Long taskId, ElectronicDrawingBomCorrectionRequest request, String month) {
    var actor = requireActor();
    if (request == null
        || request.sourceNodeId() == null
        || request.lines() == null
        || request.lines().isEmpty()
        || request.lines().size() > 30
        || request.reason() == null
        || request.reason().isBlank()
        || request.reason().length() > 500)
      throw invalid(COMMAND_INVALID, "请填写修正原因及 1–30 条材料的料号、用量和单位");
    var context = lockedContext(taskId, month, request.expectedTaskVersion(), request.expectedSourceVersionId());
    var state = resolutions.state(taskId, month);
    var selected =
        state.items().stream()
            .filter(row -> Objects.equals(row.sourceNodeId(), request.sourceNodeId()))
            .findFirst()
            .orElseThrow(() -> invalid(SOURCE_NODE_INVALID, "修正节点不属于当前报价 BOM"));
    if (!selected.canModify()) throw invalid(SOURCE_VERSION_INVALID, "当前 BOM 已不可编辑，请先发起修订");
    var original = versions.selectById(context.sourceVersionId());
    var originalNodes = nodes.findByVersionId(original.getId());
    var source =
        originalNodes.stream()
            .filter(row -> Objects.equals(row.getId(), request.sourceNodeId()))
            .findFirst()
            .orElseThrow();
    if (ElectronicDrawingRecipe.protectedRow(source, originalNodes))
      throw invalid(COMMAND_INVALID, "请在配方用量中分别确认两种材料");
    if (request.lines().size() > 1
        && originalNodes.stream()
            .anyMatch(
                row -> Objects.equals(row.getParentSourceSequence(), source.getSourceSequence())))
      throw invalid(COMMAND_INVALID, "有下级的部件不能直接拆成多条材料；请修正实际原材料行");
    var codes = new LinkedHashSet<String>();
    for (var line : request.lines()) {
      if (line == null
          || line.materialCode() == null
          || !line.materialCode().trim().matches("[0-9]{1,64}")
          || line.quantity() == null
          || line.quantity().signum() <= 0
          || line.quantity().stripTrailingZeros().scale() > 8
          || line.quantity().precision() - line.quantity().scale() > 12
          || line.unit() == null
          || line.unit().isBlank()) throw invalid(COMMAND_INVALID, "每条材料须填写数字料号、正数用量（最多8位小数）和单位");
      if (!codes.add(line.materialCode().trim())) throw invalid(COMMAND_INVALID, "同一料号请合并用量后填写");
    }
    var byCode = catalog(context, codes);
    for (var line : request.lines()) {
      var material = byCode.get(line.materialCode().trim());
      if (material.getMaterialName() == null
          || material.getMaterialName().isBlank()
          || material.getMaterialName().length() > 180
          || material.getUnit() == null
          || material.getUnit().length() > 32)
        throw invalid(COMMAND_INVALID, "料品名称或单位不符合 BOM 保存要求，请核实料品档案：" + material.getMaterialCode());
      if (material.getUnit() == null
          || !line.unit().trim().equalsIgnoreCase(material.getUnit().trim()))
        throw invalid(COMMAND_INVALID, "用量单位应与料品档案一致：" + material.getMaterialCode());
    }
    var now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    var draft = createDraft(context, original, now);
    var next = new ArrayList<ElectronicDrawingSourceNode>();
    for (var row : originalNodes) {
      if (!Objects.equals(row.getId(), source.getId())) {
        next.add(copy(row, draft.getId(), now));
        continue;
      }
      for (int index = 0; index < request.lines().size(); index++) {
        var line = request.lines().get(index);
        var material = byCode.get(line.materialCode().trim());
        var replacement = copy(row, draft.getId(), now);
        String sequence =
            request.lines().size() == 1
                ? row.getSourceSequence()
                : row.getSourceSequence() + ":C" + draft.getVersionNo() + ":" + (index + 1);
        if (sequence.length() > 128) throw invalid(COMMAND_INVALID, "节点层级过长，请联系管理员核实");
        replacement.setSourceSequence(sequence);
        replacement.setSourceName(material.getMaterialName());
        // 同一零件只校正数量时，保留图纸原文。档案规格可能就是零件自己的图号。
        boolean samePart = request.lines().size() == 1
            && material.getMaterialCode().trim().equals(row.getResolvedMaterialCode());
        if (!samePart) {
          replacement.setMaterial(material.getMaterialSpec());
          replacement.setReferenceWeight(null);
          replacement.setReferenceWeightUnit(null);
        }
        replacement.setQty(line.quantity());
        replacement.setQuantityUnit(material.getUnit().trim());
        replacement.setCorrectedFromSourceNodeId(source.getId());
        replacement.setMatchStatus(ElectronicDrawingSourceNode.MATCH_MANUAL);
        replacement.setResolvedMaterialCode(material.getMaterialCode().trim());
        replacement.setResolvedBy("USER:" + actor.userId() + ":" + actor.userName());
        replacement.setResolvedAt(now);
        next.add(replacement);
      }
    }
    return persist(context, draft, next, actor, now, "财务修正 BOM", request.reason().trim(),
        Map.of("previousVersionId", original.getId(), "versionId", draft.getId(),
            "sourceNodeId", source.getId(), "reason", request.reason().trim(), "materials", request.lines()));
  }

  @Transactional
  public ElectronicDrawingMaterialResolutionResponse saveRecipeUsage(
      Long taskId, ElectronicDrawingRecipeUsageRequest request, String month) {
    var actor = requireActor();
    if (request == null || request.groups() == null || request.groups().isEmpty())
      throw invalid(COMMAND_INVALID, "请填写配方用量");
    var context = lockedContext(taskId, month, request.expectedTaskVersion(), request.expectedSourceVersionId());
    var state = resolutions.state(taskId, month);
    var original = versions.selectById(context.sourceVersionId());
    var originalNodes = nodes.findByVersionId(original.getId());
    var groups = new LinkedHashMap<String, ElectronicDrawingRecipeUsageRequest.Group>();
    var codes = new LinkedHashSet<String>();
    for (var group : request.groups()) {
      if (group == null || group.components() == null || group.components().size() != 2)
        throw invalid(COMMAND_INVALID, "每组配方都应包含两种材料");
      var row = ElectronicDrawingMaterialResolutionService.editableRecipe(state, group.sourceNodeId());
      if (groups.put(row.sourceSequence(), group) != null)
        throw invalid(COMMAND_INVALID, "同一行配方不能重复保存");
      for (var entry : group.components()) {
        if (entry == null) throw invalid(COMMAND_INVALID, "请确认两种材料的用量");
        if (entry.materialNo() != null && !entry.materialNo().isBlank()) codes.add(entry.materialNo().trim());
      }
    }
    var byCode = catalog(context, codes);
    var now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    var draft = createDraft(context, original, now);
    var next = new ArrayList<ElectronicDrawingSourceNode>();
    for (var row : originalNodes) {
      if (groups.containsKey(row.getParentSourceSequence()) && ElectronicDrawingRecipe.componentRow(row)) continue;
      next.add(copy(row, draft.getId(), now));
      var group = groups.get(row.getSourceSequence());
      if (group == null) continue;
      var parts = ElectronicDrawingMaterialResolutionService.editableRecipe(state, row.getId()).recipeComponents();
      var children = ElectronicDrawingRecipe.resolve(row, parts, group.components(), byCode::get);
      for (var child : children) {
        var input = group.components().stream().filter(entry -> entry.model().equals(child.getDrawingCode()))
            .findFirst().orElseThrow();
        if (!child.getQuantityUnit().equals(input.unit()))
          throw invalid(COMMAND_INVALID, child.getDrawingCode() + " 的采购单位已变化，请刷新后核对用量");
        child.setMatchStatus(ElectronicDrawingSourceNode.MATCH_MANUAL);
        child.setTechnicalItemNo(null);
        if (child.getResolvedMaterialCode() != null) {
          child.setResolvedBy("USER:" + actor.userId() + ":" + actor.userName());
          child.setResolvedAt(now);
        }
        child.setCorrectedFromSourceNodeId(row.getId());
        child.setSupplementVersionId(draft.getId());
        child.setCreatedAt(now);
        child.setUpdatedAt(now);
        next.add(child);
      }
    }
    return persist(context, draft, next, actor, now, "报价员填写配方用量", "确认本单配方的采购用量",
        Map.of("previousVersionId", original.getId(), "versionId", draft.getId(), "groups", request.groups()));
  }

  private ElectronicDrawingActor requireActor() {
    var actor = actors.current();
    if (actor == null || actor.userId() == null || actor.userId() <= 0)
      throw invalid(COMMAND_INVALID, "当前报价人员身份无效");
    return actor;
  }

  private ElectronicDrawingWorkContext lockedContext(
      Long taskId, String month, Integer taskVersion, Long sourceVersion) {
    var context = contexts.loadForCurrentBusinessUnit(taskId, month);
    var preparation = preparations.selectForElectronicDrawingImport(context.preparationId());
    if (preparation == null
        || !Objects.equals(
            preparation.getElectronicWorkflowVersion(), taskVersion)
        || !Objects.equals(context.revision(), taskVersion)
        || !Objects.equals(context.sourceVersionId(), sourceVersion)
        || !Objects.equals(
            preparation.getElectronicSourceVersionId(), sourceVersion))
      throw invalid(TASK_VERSION_CONFLICT, "BOM 来源已变化，请刷新后修正");
    return context;
  }

  private Map<String, MaterialMasterRaw> catalog(ElectronicDrawingWorkContext context, LinkedHashSet<String> codes) {
    if (codes.isEmpty()) return Map.of();
    var catalog = materials.selectByLatestBatchAndCodes(codes, null, context.materialOrgCode());
    var byCode = new LinkedHashMap<String, MaterialMasterRaw>();
    for (var material : catalog)
      if (byCode.put(material.getMaterialCode().trim(), material) != null)
        throw invalid(MATERIAL_NOT_FOUND, "所选料号在当前组织有多条记录，请核实料品档案");
    if (!byCode.keySet().equals(codes)) throw invalid(MATERIAL_NOT_FOUND, "所选料号不是当前物料组织内正常启用的料品");
    return byCode;
  }

  private QuoteBomSupplementVersion createDraft(ElectronicDrawingWorkContext context,
      QuoteBomSupplementVersion original, LocalDateTime now) {
    var latest =
        versions.selectList(
            Wrappers.<QuoteBomSupplementVersion>lambdaQuery()
                .eq(QuoteBomSupplementVersion::getPreparationId, context.preparationId())
                .eq(QuoteBomSupplementVersion::getSupplementScope, original.getSupplementScope())
                .orderByDesc(QuoteBomSupplementVersion::getVersionNo)
                .last("LIMIT 1"));
    var draft = new QuoteBomSupplementVersion();
    BeanUtils.copyProperties(
        original,
        draft,
        "id",
        "compositionFingerprint",
        "versionNo",
        "submittedBy",
        "submittedByName",
        "submittedAt",
        "reviewerUserId",
        "reviewerName",
        "reviewedAt",
        "reviewComment",
        "reuseValidUntil",
        "createdAt",
        "updatedAt");
    draft.setVersionNo(Math.addExact(latest.getFirst().getVersionNo(), 1));
    draft.setVersionStatus("DRAFT");
    draft.setReusedFromVersionId(original.getId());
    draft.setCreatedAt(now);
    draft.setUpdatedAt(now);
    if (versions.insert(draft) != 1) throw new IllegalStateException("BOM 修正版创建失败");
    return draft;
  }

  private ElectronicDrawingMaterialResolutionResponse persist(ElectronicDrawingWorkContext context,
      QuoteBomSupplementVersion draft, List<ElectronicDrawingSourceNode> next, ElectronicDrawingActor actor,
      LocalDateTime now, String label, String reason, Map<String, ?> details) {
    nodes.insertAll(draft.getId(), next);
    var refreshed = contexts.attachSourceVersion(context, draft.getId(), now);
    refreshed =
        contexts.updateStage(
            refreshed,
            ElectronicDrawingWorkflowStage.MATCHED,
            actor.userId(),
            actor.userName(),
            now);
    var change = new BusinessChangeLog();
    change.setBizDomain("QUOTE_BOM");
    change.setBizType("ELECTRONIC_DRAWING");
    change.setBizId(refreshed.preparationId());
    change.setBizDetailId(draft.getId());
    change.setOaNo(refreshed.oaNo());
    change.setOaFormItemId(refreshed.oaFormItemId());
    change.setFieldName("FINANCE_BOM_CORRECTION");
    change.setFieldLabel(label);
    change.setBeforeValue(String.valueOf(draft.getReusedFromVersionId()));
    change.setAfterValue(audit(details));
    change.setChangeReason(reason);
    change.setChangedBy(actor.userId());
    change.setChangedByName(actor.userName());
    change.setChangedAt(now);
    change.setChangeSource("FINANCE_BOM_CORRECTION");
    change.setIdempotencyKey("FINANCE_BOM_CORRECTION:" + context.workflowId() + ":" + draft.getId());
    change.setCreatedAt(now);
    if (changes.insert(change) != 1) throw new IllegalStateException("BOM 修正操作记录保存失败");
    return resolutions.state(context.workflowId(), context.accountingMonth());
  }

  private static ElectronicDrawingSourceNode copy(
      ElectronicDrawingSourceNode source, Long version, LocalDateTime now) {
    var result = new ElectronicDrawingSourceNode();
    BeanUtils.copyProperties(source, result, "id", "supplementVersionId", "createdAt", "updatedAt");
    result.setSupplementVersionId(version);
    result.setCreatedAt(now);
    result.setUpdatedAt(now);
    return result;
  }

  private String audit(Map<String, ?> details) {
    try {
      return json.writeValueAsString(details);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("BOM 修正依据无法保存", e);
    }
  }

  private static ElectronicDrawingMaterialResolutionException invalid(String code, String message) {
    return new ElectronicDrawingMaterialResolutionException(code, message);
  }
}
