package com.sanhua.marketingcost.dto.technicaldata;

import java.math.BigDecimal;
import java.math.RoundingMode;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonFormat;

public final class TechnicalDataSalaryContent {
  private TechnicalDataSalaryContent() {}
  public static final String NO_INDIRECT_SOURCE = "SALARY_NO_INDIRECT";

  public static final String MANUAL_SOURCE = "TECH_SALARY_MANUAL";
  public record Manual(@JsonFormat(shape=JsonFormat.Shape.STRING) BigDecimal amount, String note) {
    public Manual {
      if (amount==null || amount.signum()<0 || amount.scale()>6 || amount.compareTo(BigDecimal.TEN.pow(12))>=0)
        throw new IllegalArgumentException("请填写有效的直接工资金额，最多六位小数");
      if (note==null || note.strip().isBlank() || note.strip().length()>500)
        throw new IllegalArgumentException("直接填写工资必须说明原因，最多500字");
      amount=amount.setScale(6);
      note=note.strip();
    }
  }

  public record DirectAdjustment(String mode, @JsonFormat(shape=JsonFormat.Shape.STRING) BigDecimal value) {
    public DirectAdjustment {
      if (!("AMOUNT".equals(mode) || "FACTOR".equals(mode)) || value == null || value.signum()<0
          || value.scale()>6 || value.compareTo(BigDecimal.TEN.pow(12))>=0)
        throw new IllegalArgumentException("直接工资金额或系数须为非负数，最多六位小数");
      value = new BigDecimal(value.stripTrailingZeros().toPlainString());
    }
    public BigDecimal apply(BigDecimal base) {
      var amount = ("AMOUNT".equals(mode) ? value : base.multiply(value)).setScale(6,RoundingMode.HALF_UP);
      if (amount.compareTo(BigDecimal.TEN.pow(12))>=0) throw new IllegalArgumentException("调整后直接工资超出范围");
      return amount;
    }
    public String explanation(BigDecimal base) {
      return "参考工资 " + base.stripTrailingZeros().toPlainString()
          + ("FACTOR".equals(mode) ? " × " + value.toPlainString() + " = " : "，技术填写 ")
          + apply(base).toPlainString() + " 元/件";
    }
  }
  public record ApprovedDirect(long versionId, String period, @JsonFormat(shape=JsonFormat.Shape.STRING) BigDecimal base,
      DirectAdjustment adjustment) {
    public BigDecimal amount() { return adjustment.apply(base); }
  }

  public record ItemEvidence(String laborType, TechnicalDataSalaryCmsSource reference,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      TechnicalDataSalaryUploadResponse upload,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      Boolean noIndirectSalary, @JsonInclude(JsonInclude.Include.NON_NULL) DirectAdjustment directAdjustment,
      @JsonInclude(JsonInclude.Include.NON_NULL) Manual manual) {
    public ItemEvidence(String type,TechnicalDataSalaryCmsSource source,TechnicalDataSalaryUploadResponse upload,Boolean noIndirect,DirectAdjustment adjust) {
      this(type,source,upload,noIndirect,adjust,null);
    }
    public ItemEvidence(String type, TechnicalDataSalaryCmsSource source, TechnicalDataSalaryUploadResponse upload, Boolean noIndirect) {
      this(type,source,upload,noIndirect,null);
    }
    public BigDecimal adoptedAmount() {
      if (directAdjustment != null) {
        if (!"DIRECT".equals(laborType) || upload != null || cmsItem()==null)
          throw new IllegalArgumentException("仅参考成品的直接人工工资允许调整");
        return directAdjustment.apply(sourceAmount());
      }
      if ("DIRECT".equals(laborType) && reference != null && reference.approvedDirect()!=null)
        return reference.approvedDirect().amount();
      return sourceAmount();
    }
    public ItemEvidence(String laborType, TechnicalDataSalaryCmsSource reference, TechnicalDataSalaryUploadResponse upload) {
      this(laborType, reference, upload, null);
    }
    public TechnicalDataSalaryCmsSource.Item cmsItem() {
      return reference == null ? null : "DIRECT".equals(laborType) ? reference.direct() : reference.indirect();
    }
    public java.math.BigDecimal sourceAmount() {
      if (Boolean.TRUE.equals(noIndirectSalary) && "INDIRECT".equals(laborType)) return java.math.BigDecimal.ZERO;
      if (manual!=null) return manual.amount();
      return upload != null ? upload.amountYuan() : cmsItem() == null ? null : cmsItem().amountYuan();
    }
  }
}
