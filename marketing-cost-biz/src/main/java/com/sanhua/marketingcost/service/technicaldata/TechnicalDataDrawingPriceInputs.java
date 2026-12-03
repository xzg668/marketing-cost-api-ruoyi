package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Manufacturing;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode;
import com.sanhua.marketingcost.service.pricing.monthly.QuotationPriceSession.Purpose;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Prices explicitly identified by the drawing declaration when there is no material master. */
public record TechnicalDataDrawingPriceInputs(String code, String name, String specification,
    String unit, Purpose purpose, String role) {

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
    for (var row : manufacturing.items()) {
      var evidence = row.evidence();
      if (evidence == null) continue;
      if (evidence.manualRaw()) {
        inputs.add(new TechnicalDataDrawingPriceInputs(row.rawMaterialNo(), evidence.rawMaterialName(),
            evidence.rawMaterialSpec(), row.unit(), Purpose.MATERIAL, "RAW"));
      }
      if (evidence.manualScrap() && "MATCHED".equals(evidence.scrapStatus())) {
        for (var scrap : evidence.scrapMappings()) {
          inputs.add(new TechnicalDataDrawingPriceInputs(scrap.materialNo(), scrap.name(),
              ElectronicDrawingSupplyMode.scrapPriceSpecification(scrap.materialNo()), "KG", Purpose.SCRAP, "SCRAP"));
        }
      }
    }
    return List.copyOf(inputs);
  }

  public boolean matches(String materialCode, String priceUnit) {
    return Objects.equals(materialCode, code) && Objects.equals(priceUnit, unit);
  }
}
