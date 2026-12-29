package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataManufacturingSaveRequest;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewRequest;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.MakePartUsage;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Manufacturing;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.RawMaterial;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.ManufacturingScrap;
import com.sanhua.marketingcost.entity.BomCostingRow;
import com.sanhua.marketingcost.entity.MakePartPriceCalcRow;
import com.sanhua.marketingcost.enums.QuotePriceScenarioType;
import com.sanhua.marketingcost.service.MakePartConsumption;
import com.sanhua.marketingcost.service.MakePartPriceGenerationService;
import com.sanhua.marketingcost.service.PricePrepareItemClassifier;
import com.sanhua.marketingcost.service.PricePrepareScenarioContext;
import com.sanhua.marketingcost.service.pricing.SupplierPriceReviewContext;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** 只展示本款过滤后实际计算自制件价格的投料。原已有 BOM 和技术手填缺口仍分别保留。 */
@Service
public class TechnicalMakePartDetails {
  private final TechnicalDataManufacturingApplicationService manufacturing;
  private final TechnicalDataBomPreviewService preview;
  private final PricePrepareItemClassifier classifier;
  private final MakePartPriceGenerationService generation;

  public TechnicalMakePartDetails(TechnicalDataManufacturingApplicationService manufacturing,
      TechnicalDataBomPreviewService preview, PricePrepareItemClassifier classifier,
      MakePartPriceGenerationService generation) {
    this.manufacturing = manufacturing;
    this.preview = preview;
    this.classifier = classifier;
    this.generation = generation;
  }

  public record Line(String parentPath, String parentMaterialNo, String parentName, String parentModel,
      String originalMaterialNo, String rawMaterialNo, String rawName, String rawSpec, String rawModel,
      String unit, BigDecimal quantityPerParent, BigDecimal grossWeightKg, BigDecimal netWeightG,
      BigDecimal netLengthMm, boolean noScrap,
      List<ManufacturingScrap> scraps, boolean corrected) {}

  public record Sheet(Integer expectedVersion, Long sourceVersionId, String sourceFingerprint,
      String sourceRevision, List<Line> lines) {}

  public record Change(Integer expectedVersion, Long sourceVersionId, String sourceFingerprint,
      String sourceRevision, String parentPath, String originalMaterialNo, boolean explicitScrap,
      TechnicalDataManufacturingSaveRequest.Item material, boolean clearNetLength) {
    /** 旧窗口修改重量时不传净长。只有用户明确清空时才删除已保存的值。 */
    BigDecimal netLengthFor(BigDecimal previous) {
      var length = material.getNetLengthMm();
      if (length == null) return clearNetLength ? null : previous;
      if (length.signum() <= 0) throw new IllegalArgumentException("单件净长须大于 0 mm，未知时可留空");
      return length;
    }
  }

  public Sheet read(Long productId, TechnicalDataActor actor) {
    var target = manufacturing.usageTarget(productId, actor);
    var product = target.product();
    var task = target.task();
    var result = preview.preview(product.getOaFormItemId(),
        new TechnicalDataPreviewRequest(product.getAccountingMonth(), task.getBusinessUnitType(),
            task.getApplicableOrgCode(), productId, product.getRowVersion(), null, null), actor);
    var calculation = result.calculation();
    if (!"GALLERY".equals(result.source()) || calculation == null)
      throw new IllegalArgumentException("请先核实本产品当前 BOM，再检查自制件明细");
    var scenario = new PricePrepareScenarioContext(QuotePriceScenarioType.FINANCE_QUOTE_BASE,
        "TECHNICAL", "TECHNICAL", Map.of(), new SupplierPriceReviewContext(product.getOaFormItemId()))
        .withTechnicalInput(calculation);
    var lines = new ArrayList<Line>();
    var children = target.source().nodes().stream().flatMap(node -> node.existingChildren().stream())
        .filter(child -> "采购件".equals(child.shapeAttr()) && child.nodeKey().endsWith("/"))
        .collect(Collectors.toMap(child -> MakePartUsage.key(parentPath(child.nodeKey()), child.materialCode()),
            child -> child, (first, repeated) -> first));
    for (var item : classifier.classify(result.settlementRows())) {
      if (!PricePrepareItemClassifier.ITEM_TYPE_MAKE_PART.equals(item.getItemType())) continue;
      var parent = item.getBomRow();
      if (parent.getQtyPerTop() == null || parent.getQtyPerTop().signum() <= 0) continue;
      var uses = target.saved().makePartUsages().stream().filter(use -> parent.getPath().equals(use.parentPath()))
          .collect(Collectors.toMap(use -> use.material().rawMaterialNo(), use -> use));
      var rows = generation.calculateForBomRow(parent, calculation.context().scanAt(), scenario, false);
      var byRaw = rows.stream().filter(row -> row.getChildMaterialNo() != null && !MakePartConsumption.nonWeightRaw(row))
          .collect(Collectors.groupingBy(MakePartPriceCalcRow::getChildMaterialNo, LinkedHashMap::new, Collectors.toList()));
      byRaw.forEach((raw, group) -> {
        var use = uses.get(raw);
        var original = use == null ? raw : use.originalMaterialNo();
        var child = children.get(MakePartUsage.key(parent.getPath(), original));
        if (child != null) lines.add(line(parent, original, group, use, child.materialModel()));
      });
    }
    return new Sheet(product.getRowVersion(), target.source().sourceVersionId(), target.source().fingerprint(),
        result.sourceRevision(), List.copyOf(lines));
  }

  static String parentPath(String path) {
    return path.substring(0, path.lastIndexOf('/', path.length() - 2) + 1);
  }

  /** 修订已确认的图库时只跟随明确的节点对应关系。不同版本不得按同料号套用。 */
  static List<MakePartUsage> revisedUsages(Manufacturing saved, Long sourceId, Long targetId,
      Map<Long, Long> nodes) {
    if (saved == null || saved.makePartUsages().isEmpty() || saved.evidence() == null
        || !Objects.equals(saved.evidence().drawingSourceVersionId(), sourceId)) return List.of();
    if (Objects.equals(sourceId, targetId)) return saved.makePartUsages();
    return saved.makePartUsages().stream().map(use -> {
      var segments = use.parentPath().split("/", -1);
      for (int i = 0; i < segments.length; i++) {
        if (!segments[i].startsWith("ED:")) continue;
        var node = nodes.get(Long.valueOf(segments[i].substring(3)));
        if (node == null) throw new IllegalArgumentException("自制件用料位置已变化，请重新核实来源");
        segments[i] = "ED:" + node;
      }
      var path = String.join("/", segments);
      var row = use.material();
      var copy = new RawMaterial(MakePartUsage.key(path, use.originalMaterialNo()), path, targetId,
          row.parentMaterialNo(), row.rawMaterialNo(), row.rawMaterialDrawingNo(), row.netWeightKg(),
          row.quantityPerParent(), row.unit(), row.sourceReference(), row.grossWeightKg(), row.netLengthMm(), row.evidence());
      return new MakePartUsage(path, use.originalMaterialNo(), copy);
    }).toList();
  }

  static Line line(BomCostingRow parent, String original, List<MakePartPriceCalcRow> rows,
      MakePartUsage use, String model) {
    var first = rows.getFirst();
    var scraps = use != null ? use.material().evidence().scrapMappings() : rows.stream()
        .filter(row -> row.getScrapCode() != null && !row.getScrapCode().isBlank())
        .map(row -> new ManufacturingScrap(row.getScrapCode(), row.getScrapName(), "kg")).distinct().toList();
    return new Line(parent.getPath(), parent.getMaterialCode(), parent.getMaterialName(), parent.getMaterialSpec(),
        original, first.getChildMaterialNo(), first.getChildMaterialName(), first.getChildMaterialSpec(),
        use == null ? model : use.material().evidence().rawMaterialModel(), first.getStockUnit(), first.getQtyPerParent(),
        first.getGrossWeightG() == null ? null : first.getGrossWeightG().movePointLeft(3), first.getNetWeightG(),
        use == null ? null : use.material().netLengthMm(),
        Boolean.TRUE.equals(first.getNoScrapConfirmed()), scraps, use != null);
  }

  public void save(Long productId, Change request, TechnicalDataActor actor) {
    if (request == null || request.material() == null || !request.material().getUnknownFields().isEmpty())
      throw new IllegalArgumentException("请填写需要修改的自制件用料");
    var sheet = read(productId, actor);
    var line = selected(sheet, request);
    manufacturing.saveUsage(productId, actor, line, request);
  }

  static Line selected(Sheet sheet, Change request) {
    if (!Objects.equals(sheet.expectedVersion(), request.expectedVersion())
        || !Objects.equals(sheet.sourceVersionId(), request.sourceVersionId())
        || !Objects.equals(sheet.sourceFingerprint(), request.sourceFingerprint())
        || !Objects.equals(sheet.sourceRevision(), request.sourceRevision()))
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT, "自制件明细已变化，请刷新后重试");
    var line = sheet.lines().stream().filter(row -> row.parentPath().equals(request.parentPath())
        && row.originalMaterialNo().equals(request.originalMaterialNo())).findFirst()
        .orElseThrow(() -> new IllegalArgumentException("请选择本产品过滤后参与核算的自制件用料"));
    if (sheet.lines().stream().anyMatch(row -> row != line && line.parentPath().equals(row.parentPath())
        && row.rawMaterialNo().equals(Objects.toString(request.material().getRawMaterialNo(), "").strip())))
      throw new IllegalArgumentException("该自制件已有这项原材料，请核实各项用料");
    return line;
  }
}
