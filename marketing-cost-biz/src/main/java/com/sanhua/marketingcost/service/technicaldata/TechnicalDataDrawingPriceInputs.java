package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Manufacturing;
import com.sanhua.marketingcost.entity.QuoteTechDataVersion;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode;
import com.sanhua.marketingcost.service.pricing.monthly.QuotationPriceSession.Purpose;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Prices explicitly identified by the drawing declaration when there is no material master. */
public record TechnicalDataDrawingPriceInputs(String code, String name, String specification,
    String unit, Purpose purpose, String role) {

  public static List<TechnicalDataDrawingPriceInputs> fromVersion(TechnicalDataVersionContentCodec content,
      QuoteTechDataVersion version) {
    var complete = content.technicalBom(version);
    return complete == null ? from(content.manufacturing(version)) : fromBom(complete);
  }

  public static List<TechnicalDataDrawingPriceInputs> from(Manufacturing manufacturing) {
    if (manufacturing == null) return List.of();
    var inputs = new ArrayList<TechnicalDataDrawingPriceInputs>();
    if (manufacturing.supplies() != null) for (var supply : manufacturing.supplies()) {
      if (supply.catalogMatched() || "MANUFACTURE".equals(supply.mode())) continue;
      String number = supply.itemNo() == null || supply.itemNo().isBlank() ? supply.drawingNo() : supply.itemNo();
      String spec = ElectronicDrawingSupplyMode.priceSpecification(supply.mode(), number);
      boolean fee = "OUTSOURCE".equals(supply.mode());
      inputs.add(new TechnicalDataDrawingPriceInputs(ElectronicDrawingSupplyMode.costingCode(supply.mode(), number),
          supply.name(), spec, supply.unit(), fee ? Purpose.OUTSOURCE_PROCESS_FEE : Purpose.MATERIAL,
          fee ? "OUTSOURCE_PROCESS_FEE" : "DRAWING_PURCHASE"));
    }
    if (manufacturing.items() == null) return List.copyOf(inputs);
    for (var row : manufacturing.pricingMaterials()) {
      var evidence = row.evidence();
      if (evidence == null) continue;
      if (evidence.manualRaw()) {
        inputs.add(new TechnicalDataDrawingPriceInputs(row.rawMaterialNo(), evidence.rawMaterialName(),
            evidence.rawMaterialSpec(), row.unit(), Purpose.MATERIAL, "RAW"));
      }
      if ("MATCHED".equals(evidence.scrapStatus())) {
        for (var scrap : evidence.scrapMappings()) {
          if (evidence.manualScrap() || "APPROVED".equals(scrap.entryMode())) inputs.add(scrapInput(scrap));
        }
      }
    }
    return List.copyOf(inputs);
  }

  /** 只声明本次补录树中已经确认的计价身份。是否用价仍取决于结算行。 */
  private static List<TechnicalDataDrawingPriceInputs> fromBom(TechnicalBomContent bom) {
    if (bom == null || !bom.ready()) return List.of();
    var inputs = new ArrayList<TechnicalDataDrawingPriceInputs>();
    for (var node : bom.nodes()) {
      if (ElectronicDrawingSupplyMode.isPriceCode(node.resolvedMaterialCode())) {
        boolean fee = "委外加工件".equals(node.input().attribute());
        inputs.add(new TechnicalDataDrawingPriceInputs(node.resolvedMaterialCode(), node.input().name(),
            node.input().specification(), node.purchasingUnit(),
            fee ? Purpose.OUTSOURCE_PROCESS_FEE : Purpose.MATERIAL, fee ? "OUTSOURCE_PROCESS_FEE" : "DRAWING_PURCHASE"));
      }
      if (node.scrapChoice() != null && !node.scrapChoice().noScrap()) {
        inputs.add(scrapInput(node.scrapChoice().scrap()));
      }
      var raw = node.rawMaterial();
      if (raw == null) continue;
      var evidence = raw.evidence();
      if (evidence.manualRaw()) {
        inputs.add(new TechnicalDataDrawingPriceInputs(raw.rawMaterialNo(), evidence.rawMaterialName(),
            evidence.rawMaterialSpec(), raw.unit(), Purpose.MATERIAL, "RAW"));
      }
      if ("MATCHED".equals(evidence.scrapStatus())) {
        for (var scrap : evidence.scrapMappings()) {
          inputs.add(scrapInput(scrap));
        }
      }
    }
    return List.copyOf(inputs);
  }

  private static TechnicalDataDrawingPriceInputs scrapInput(
      com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.ManufacturingScrap scrap) {
    return new TechnicalDataDrawingPriceInputs(scrap.materialNo(), scrap.name(),
        ElectronicDrawingSupplyMode.scrapPriceSpecification(scrap.materialNo()), "KG", Purpose.SCRAP, "SCRAP");
  }

  public boolean matches(String materialCode, String priceUnit) {
    return Objects.equals(materialCode, code) && Objects.equals(priceUnit, unit);
  }
}
