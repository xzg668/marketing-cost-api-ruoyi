package com.sanhua.marketingcost.service.technicaldata;

import static com.sanhua.marketingcost.service.furnace.FurnaceProcesses.normalized;

import com.sanhua.marketingcost.dto.FurnaceCostSheet.Part;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingPreparationSource;
import com.sanhua.marketingcost.service.furnace.FurnaceDivision;
import com.sanhua.marketingcost.service.furnace.FurnaceMaterialMaster;
import com.sanhua.marketingcost.service.furnace.FurnaceProcesses;
import com.sanhua.marketingcost.service.furnace.FurnaceProcesses.Component;
import com.sanhua.marketingcost.service.quotebom.CurrentU9BomGateway;
import com.sanhua.marketingcost.service.quotebom.CurrentU9BomResult;
import com.sanhua.marketingcost.service.quotebom.MonthlyBomSnapshotDetailService;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** 技术选择有炉焊时，只按当前报价可见的清单带出候选工序。只有保存辅料才改变本次资料。 */
@Service
public class TechnicalFurnaceSuggestions {
  private record BomPart(String organization, String material, String drawing) {}

  private final TechnicalBomContextQuery contexts;
  private final CurrentU9BomGateway u9;
  private final MonthlyBomSnapshotDetailService monthly;
  private final TechnicalBomSavedSourceQuery saved;
  private final TechnicalDataReadPolicy reads;
  private final ElectronicDrawingPreparationSource gallery;
  private final FurnaceMaterialMaster materials;
  private final TechnicalFurnaceCatalog catalog;

  public TechnicalFurnaceSuggestions(TechnicalBomContextQuery contexts, CurrentU9BomGateway u9,
      MonthlyBomSnapshotDetailService monthly, TechnicalBomSavedSourceQuery saved, TechnicalDataReadPolicy reads,
      ElectronicDrawingPreparationSource gallery, FurnaceMaterialMaster materials, TechnicalFurnaceCatalog catalog) {
    this.contexts = contexts;
    this.u9 = u9;
    this.monthly = monthly;
    this.saved = saved;
    this.reads = reads;
    this.gallery = gallery;
    this.materials = materials;
    this.catalog = catalog;
  }

  List<Part> find(QuoteTechTask task, QuoteTechProduct product, TechnicalDataActor actor, FurnaceDivision division) {
    if (division != FurnaceDivision.PARTS && division != FurnaceDivision.VALVE) return List.of();
    var history = catalog.processes();
    if (history.isEmpty()) return List.of();
    var context = contexts.read(task, product).context();
    var parts = components(context, actor);
    return FurnaceProcesses.match(division, identities(parts), history);
  }

  private List<BomPart> components(QuoteBomReadContext context, TechnicalDataActor actor) {
    var original = u9.preview(context);
    if (original.status() == CurrentU9BomResult.Status.AVAILABLE) {
      var rows = original.monthlySnapshotId() == null
          ? monthly.readU9(context, original.syncBatchId(), original.subtreeRootId())
          : monthly.load(original.monthlySnapshotId());
      return rows.stream().filter(row -> row.getLevel() != null && row.getLevel() > 0)
          .map(row -> new BomPart(MaterialOrganization.fromPriceOrgCode(row.getPriceOrgCode()).getCode(),
              row.getMaterialCode(), null)).distinct().toList();
    }
    if (original.status() != CurrentU9BomResult.Status.NOT_FOUND)
      throw new IllegalStateException("当前物料清单读取失败，请核对来源或手工添加炉焊明细");

    var complete = saved.forInspection(context);
    if (complete != null) {
      var visible = reads.version(complete.product(), complete.module(), actor, null);
      if (!Objects.equals(visible, complete.version().getId())) return List.of();
      return complete.bom().nodes().stream().filter(node -> node.pending() == null)
          .map(node -> new BomPart(node.reference() == null || node.reference().materialOrgCode() == null
              ? context.materialOrganizationCode() : node.reference().materialOrgCode(), node.resolvedMaterialCode(),
              node.input().drawing() == null ? null : node.input().drawing().code())).distinct().toList();
    }

    return gallery.componentDetails(context.oaFormItemId(), context.accountingMonth(),
            context.businessUnitType(), context.priceOrgCode()).stream()
        .filter(row -> row.getLevel() != null && row.getLevel() > 0)
        .map(row -> new BomPart(context.materialOrganizationCode(), row.getMaterialCode(), row.getDrawingNo()))
        .distinct().toList();
  }

  private List<Component> identities(List<BomPart> parts) {
    // 按组织批量取档案，保留清单顺序。缺少料号的图纸仍能直接按图号匹配。
    var codes = parts.stream().filter(part -> !normalized(part.material()).isEmpty())
        .collect(Collectors.groupingBy(BomPart::organization, Collectors.mapping(BomPart::material, Collectors.toSet())));
    var masters = new LinkedHashMap<String, Map<String, FurnaceMaterialMaster.Identity>>();
    codes.forEach((org, ids) -> masters.put(org, materials.components(org, ids)));
    return parts.stream().map(part -> {
      var master = masters.getOrDefault(part.organization(), Map.of()).get(normalized(part.material()));
      return new Component(part.drawing(), master == null ? null : master.drawing(),
          master == null ? null : master.specification());
    }).toList();
  }
}
