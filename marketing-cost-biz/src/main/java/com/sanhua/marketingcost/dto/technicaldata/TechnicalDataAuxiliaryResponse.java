package com.sanhua.marketingcost.dto.technicaldata;

import com.sanhua.marketingcost.dto.FurnaceCostSheet;
import com.sanhua.marketingcost.service.furnace.FurnaceDivision;
import java.math.BigDecimal;
import java.util.List;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataAuxiliaryContent.ItemEvidence;

public record TechnicalDataAuxiliaryResponse(Long taskId, Long productId, String materialNo,
    String productName, String productModel, String accountingMonth, Long draftVersionId,
    Integer draftVersionNo, String draftVersionStatus, Integer expectedVersion, String moduleStatus,
    String entryMode, boolean editable, boolean historical, boolean manualEntryAllowed, BigDecimal totalAmount,
    List<Item> items, List<String> issues, FurnaceCostSheet furnace, FurnaceDivision furnaceDivision, Boolean noFurnace,
    String vacuumModel, boolean vacuumOnly, com.sanhua.marketingcost.service.vacuum.PlateVacuumEntry vacuum) {
  public record Item(Long id, Integer lineNo, String itemKey, String name,
      BigDecimal sourceAmount, BigDecimal amount, ItemEvidence source) {}
}
