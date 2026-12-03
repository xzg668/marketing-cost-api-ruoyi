package com.sanhua.marketingcost.dto.technicaldata;

public final class TechnicalDataSalaryContent {
  private TechnicalDataSalaryContent() {}
  public static final String NO_INDIRECT_SOURCE = "SALARY_NO_INDIRECT";

  public record ItemEvidence(String laborType, TechnicalDataSalaryCmsSource reference,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      TechnicalDataSalaryUploadResponse upload,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      Boolean noIndirectSalary) {
    public ItemEvidence(String laborType, TechnicalDataSalaryCmsSource reference, TechnicalDataSalaryUploadResponse upload) {
      this(laborType, reference, upload, null);
    }
    public TechnicalDataSalaryCmsSource.Item cmsItem() {
      return reference == null ? null : "DIRECT".equals(laborType) ? reference.direct() : reference.indirect();
    }
    public java.math.BigDecimal sourceAmount() {
      if (Boolean.TRUE.equals(noIndirectSalary) && "INDIRECT".equals(laborType)) return java.math.BigDecimal.ZERO;
      return upload != null ? upload.amountYuan() : cmsItem() == null ? null : cmsItem().amountYuan();
    }
  }
}
