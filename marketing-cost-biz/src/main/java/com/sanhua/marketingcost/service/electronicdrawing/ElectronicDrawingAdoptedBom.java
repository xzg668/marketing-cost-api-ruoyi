package com.sanhua.marketingcost.service.electronicdrawing;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode;
import com.sanhua.marketingcost.entity.QuoteBomSupplementDetail;
import com.sanhua.marketingcost.entity.QuoteBomSupplementVersion;
import com.sanhua.marketingcost.mapper.QuoteBomSupplementDetailMapper;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingBomScope.Branch;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingBomScope.Plan;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingBomScope.State;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomAssembler.MaterialSnapshot;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomAssembler.Nature;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingU9SubBomPort.SubBomResult;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingU9SubBomPort.U9Node;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** 财务查看和技术补录共用已确认的节点关系及用量。相同料号按图库位置分别挂接。 */
public record ElectronicDrawingAdoptedBom(List<QuoteBomSupplementDetail> rows,
    Map<Long, QuoteBomSupplementDetail> anchors, Map<String, List<QuoteBomSupplementDetail>> children) {

  public static ElectronicDrawingAdoptedBom read(QuoteBomSupplementDetailMapper details,
      ElectronicDrawingWorkContext context, QuoteBomSupplementVersion version) {
    if (!"APPROVED".equals(version.getVersionStatus())
        || !org.springframework.util.StringUtils.hasText(version.getCompositionFingerprint())) return null;
    if (!Objects.equals(version.getQuoteProductCode(), context.quoteProductCode()))
      throw new IllegalStateException("已确认 BOM 与本产品不一致");
    var rows = details.selectList(Wrappers.<QuoteBomSupplementDetail>lambdaQuery()
        .eq(QuoteBomSupplementDetail::getSupplementVersionId, version.getId())
        .orderByAsc(QuoteBomSupplementDetail::getLineNo));
    validateTree(context, version.getId(), rows);
    var children = new HashMap<String, List<QuoteBomSupplementDetail>>();
    var anchors = new HashMap<Long, QuoteBomSupplementDetail>();
    for (var row : rows) {
      if (row.getLevel() > 0) children.computeIfAbsent(parentPath(row.getPath()), ignored -> new ArrayList<>()).add(row);
      if (row.getSourceElectronicNodeId() != null && "E_DRAWING".equals(row.getNodeSourceType())
          && anchors.putIfAbsent(row.getSourceElectronicNodeId(), row) != null)
        throw new IllegalStateException("已确认 BOM 的图库节点重复");
    }
    return new ElectronicDrawingAdoptedBom(rows, anchors, children);
  }

  public static U9Node descendant(QuoteBomSupplementDetail anchor, QuoteBomSupplementDetail child) {
    return new U9Node(child.getPath(),
          Objects.equals(parentPath(child.getPath()), anchor.getPath()) ? null : parentPath(child.getPath()),
          child.getSourceRawHierarchyId(), child.getSourceU9BomId(), child.getMaterialCode(),
          child.getMaterialName(), child.getMaterialSpec(), child.getMaterialModel(), child.getDrawingNo(),
          child.getShapeAttr(), child.getMainCategoryCode(), child.getSourceCategory(), child.getCostElementCode(),
          child.getBomPurpose(), child.getBomVersion(), child.getQtyPerParent(), child.getParentBaseQty(),
          child.getUnit(), child.getSortSeq());
  }

  /** 已确认后不再根据当前 U9、物料形态和排除规则决定要展示哪些分支。 */
  public Plan displayPlan(ElectronicDrawingWorkContext context, List<ElectronicDrawingSourceNode> sources) {
    var expanded = rows.stream().filter(row -> "U9_EXPANDED".equals(row.getNodeSourceType()))
        .collect(Collectors.groupingBy(QuoteBomSupplementDetail::getSourceElectronicNodeId));
    var branches = new LinkedHashMap<Long, Branch>();
    for (var source : sources) {
      var anchor = anchors.get(source.getId());
      if (anchor == null) {
        branches.put(source.getId(), new Branch(source, null, State.EXCLUDED, "本单已确认 BOM 未采用该图库行", null));
        continue;
      }
      var material = new MaterialSnapshot(anchor.getMaterialCode(), anchor.getMaterialName(), anchor.getMaterialSpec(),
          anchor.getMaterialModel(), anchor.getDrawingNo(), anchor.getShapeAttr(), anchor.getMainCategoryCode(),
          anchor.getSourceCategory(), anchor.getCostElementCode(), anchor.getUnit());
      var adopted = expanded.getOrDefault(source.getId(), List.of()).stream()
          .map(child -> descendant(anchor, child)).toList();
      var subBom = adopted.isEmpty() ? null : SubBomResult.available(anchor.getMaterialCode(),
          context.priceOrgCode(), context.materialOrgCode(), adopted);
      var state = subBom != null ? State.U9_READY
          : Nature.parse(anchor.getShapeAttr()) == Nature.PURCHASE ? State.PURCHASE : State.DRAWING_READY;
      branches.put(source.getId(), new Branch(source, material, state, "沿用本单已确认的 BOM", subBom));
    }
    return new Plan(List.of(), branches, Set.of());
  }

  private static void validateTree(ElectronicDrawingWorkContext context,
      Long versionId, List<QuoteBomSupplementDetail> rows) {
    if (rows == null || rows.isEmpty()) throw new IllegalStateException("已确认的图库 BOM 明细为空");
    var byPath = new LinkedHashMap<String, QuoteBomSupplementDetail>();
    for (var row : rows) {
      if (!Objects.equals(row.getSupplementVersionId(), versionId)
          || !Objects.equals(row.getOaFormItemId(), context.oaFormItemId())
          || !Objects.equals(row.getQuoteProductCode(), context.quoteProductCode())
          || row.getLevel() == null || row.getLevel() < 0 || row.getPath() == null
          || !row.getPath().startsWith("/") || !row.getPath().endsWith("/")
          || byPath.putIfAbsent(row.getPath(), row) != null)
        throw new IllegalStateException("已确认 BOM 的归属或节点路径不一致");
    }
    var roots = rows.stream().filter(row -> row.getLevel() == 0).toList();
    if (roots.size() != 1 || !Objects.equals(roots.getFirst().getMaterialCode(), context.quoteProductCode()) || rows.size() == 1)
      throw new IllegalStateException("已确认 BOM 缺少唯一的产品根节点或下级");
    for (var row : rows) {
      if (row.getLevel() == 0) continue;
      var parent = byPath.get(parentPath(row.getPath()));
      if (parent == null || parent.getLevel() + 1 != row.getLevel()
          || !Objects.equals(parent.getMaterialCode(), row.getParentCode()))
        throw new IllegalStateException("已确认 BOM 存在未接入的下级节点");
    }
  }

  private static String parentPath(String path) {
    int end = path.lastIndexOf('/', path.length() - 2);
    return path.substring(0, end + 1);
  }
}
