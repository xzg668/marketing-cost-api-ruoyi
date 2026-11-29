package com.sanhua.marketingcost.dto.technicaldata;

import java.time.LocalDateTime;
import java.util.List;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataModuleType;

public record TechnicalDataPreviewResponse(
    Identity identity, String inputRevision, String sourceRevision, String ruleRevision,
    String checkRevision, LocalDateTime checkedAt, List<Module> modules,
    List<TechnicalDataSharedModuleInfo> sharedModules, Readiness technicalReadiness,
    Readiness financialReadiness,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataBomPreviewService.Result bom,
    List<com.sanhua.marketingcost.service.technicaldata.TechnicalDataPricePreviewService.Demand> priceDemands) {
  public TechnicalDataPreviewResponse(Identity identity,String inputRevision,String sourceRevision,String ruleRevision,
      String checkRevision,LocalDateTime checkedAt,List<Module> modules,List<TechnicalDataSharedModuleInfo> sharedModules,
      Readiness technicalReadiness,Readiness financialReadiness) {
    this(identity,inputRevision,sourceRevision,ruleRevision,checkRevision,checkedAt,modules,sharedModules,
        technicalReadiness,financialReadiness,null,List.of());
  }
  public TechnicalDataPreviewResponse { modules = List.copyOf(modules); sharedModules = List.copyOf(sharedModules); priceDemands=List.copyOf(priceDemands); }
  public enum State { NOT_APPLICABLE, AVAILABLE, INPUT_COMPLETE, MISSING, WAITING, NOT_CHECKED, ERROR }
  public enum Readiness { READY, INCOMPLETE, UNCONFIRMED }
  public record Identity(Long quoteItemId, Long formId, String month, String businessUnit,
      String priceOrgCode, String materialOrgCode, String productCode, Long productId,
      Integer productVersion, Long actorId) {}
  public record Module(TechnicalDataModuleType type, State state, String reasonCode,
      String message, String sourceReference, boolean editable,
      String inputRevision,String sourceRevision,String checkRevision) {
    public Module(TechnicalDataModuleType type,State state,String reasonCode,String message,String sourceReference,boolean editable) {
      this(type,state,reasonCode,message,sourceReference,editable,null,null,null);
    }
  }
}
