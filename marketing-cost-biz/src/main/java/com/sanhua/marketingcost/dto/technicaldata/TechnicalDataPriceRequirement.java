package com.sanhua.marketingcost.dto.technicaldata;

import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode;

public record TechnicalDataPriceRequirement(String itemKey, String materialNo, String name, String model,
    String organizationCode, String unit, String currency, java.util.List<String> roles,
    String status, java.math.BigDecimal unitPrice, String message,
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    String specification) {
  public TechnicalDataPriceRequirement(String itemKey,String materialNo,String name,String model,String organizationCode,
      String unit,String currency,java.util.List<String> roles,String status,java.math.BigDecimal unitPrice,String message) {
    this(itemKey,materialNo,name,model,organizationCode,unit,currency,roles,status,unitPrice,message,null);
  }
  public String claimKey(String businessUnit) { return TechnicalDataPriceIdentity.claim(materialNo,specification,organizationCode,businessUnit,unit,currency); }
  public String label() {
    if (materialNo == null || materialNo.isBlank()) return specification;
    return ElectronicDrawingSupplyMode.isPriceCode(materialNo) && specification != null && !specification.isBlank()
        ? specification : materialNo;
  }
  public boolean fixedOnly() {
    return roles != null && roles.contains(com.sanhua.marketingcost.service.costing.QuoteItemOem.COMPRESSOR);
  }
  public boolean requiresEntry() { return "MISSING".equals(status) || "REVISION".equals(status); }
}
