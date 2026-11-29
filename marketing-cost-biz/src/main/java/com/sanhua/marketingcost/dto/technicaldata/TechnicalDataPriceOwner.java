package com.sanhua.marketingcost.dto.technicaldata;

public record TechnicalDataPriceOwner(String materialNo, Long moduleId, Long productId, Long taskId,
    String assigneeName, String moduleStatus, String taskStatus, Long versionId,
    String organizationCode, String businessUnit, String unit, String currency, String productMaterialNo,
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String itemKey) {
  public TechnicalDataPriceOwner(String materialNo,Long moduleId,Long productId,Long taskId,String assigneeName,String moduleStatus,String taskStatus,Long versionId,
      String organizationCode,String businessUnit,String unit,String currency,String productMaterialNo) {
    this(materialNo,moduleId,productId,taskId,assigneeName,moduleStatus,taskStatus,versionId,organizationCode,businessUnit,unit,currency,productMaterialNo,null);
  }
  public TechnicalDataPriceOwner forItem(TechnicalDataPriceRequirement row) {
    return new TechnicalDataPriceOwner(row.materialNo(),moduleId,productId,taskId,assigneeName,moduleStatus,taskStatus,versionId,organizationCode,businessUnit,unit,currency,productMaterialNo,row.specification()==null?null:row.itemKey());
  }
}
