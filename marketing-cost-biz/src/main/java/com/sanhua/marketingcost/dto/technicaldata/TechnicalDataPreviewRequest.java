package com.sanhua.marketingcost.dto.technicaldata;

import com.sanhua.marketingcost.service.technicaldata.TechnicalBomRows;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataModuleType;
import java.util.List;
import java.util.Set;
import java.util.EnumSet;

/** In-memory user input, never client assertions about completeness or approval. */
public record TechnicalDataPreviewRequest(
    String accountingMonth, String businessUnitType, String priceOrgCode,
    Long productId, Integer expectedProductVersion, String expectedSourceRevision, Inputs inputs) {
  public record Inputs(
      TechnicalDataProfileUpdateRequest profile,
      List<TechnicalBomRows.Row> bom,
      TechnicalDataManufacturingSaveRequest manufacturing,
      TechnicalDataPackageSaveRequest packaging,
      TechnicalDataAuxiliarySaveRequest auxiliary,
      TechnicalDataSolderSaveRequest solder,
      TechnicalDataSalarySaveRequest salary,
      TechnicalDataNetLossSaveRequest netLoss,
      TechnicalDataPriceSaveRequest prices,
      TechnicalBomSaveRequest bomReference) {
    public Inputs(TechnicalDataProfileUpdateRequest profile, List<TechnicalBomRows.Row> bom,
        TechnicalDataManufacturingSaveRequest manufacturing, TechnicalDataPackageSaveRequest packaging,
        TechnicalDataAuxiliarySaveRequest auxiliary, TechnicalDataSolderSaveRequest solder,
        TechnicalDataSalarySaveRequest salary, TechnicalDataNetLossSaveRequest netLoss, TechnicalDataPriceSaveRequest prices) {
      this(profile,bom,manufacturing,packaging,auxiliary,solder,salary,netLoss,prices,null);
    }
    public Inputs { bom = bom == null ? null : List.copyOf(bom); }
    public Set<TechnicalDataModuleType> supplied() {
      var types = EnumSet.noneOf(TechnicalDataModuleType.class);
      if (profile != null) types.add(TechnicalDataModuleType.PROFILE);
      if (bom != null || bomReference != null) types.add(TechnicalDataModuleType.DRAWING_BOM);
      if (manufacturing != null) types.add(TechnicalDataModuleType.MANUFACTURING);
      if (packaging != null) types.add(TechnicalDataModuleType.PACKAGE);
      if (auxiliary != null) types.add(TechnicalDataModuleType.AUXILIARY);
      if (solder != null) types.add(TechnicalDataModuleType.SOLDER);
      if (salary != null) types.add(TechnicalDataModuleType.SALARY);
      if (netLoss != null) types.add(TechnicalDataModuleType.NET_LOSS);
      if (prices != null) types.add(TechnicalDataModuleType.PRICE);
      return Set.copyOf(types);
    }
  }
}
