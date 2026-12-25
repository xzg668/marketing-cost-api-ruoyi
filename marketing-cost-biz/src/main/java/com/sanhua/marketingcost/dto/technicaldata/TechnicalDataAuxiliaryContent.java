package com.sanhua.marketingcost.dto.technicaldata;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.sanhua.marketingcost.dto.FurnaceCostSheet;

/** 原始依据随明细冻结，本次金额单独保存，不能覆盖参考值。 */
public final class TechnicalDataAuxiliaryContent {
  public static final String MANUAL_AMOUNT = "MANUAL_AMOUNT";
  public static final String MANUAL_SOURCE = "MANUAL_AUXILIARY";
  public static final String MANUAL_NAME = "辅料合计（直接填写）";

  private TechnicalDataAuxiliaryContent() {}
  public record CmsEvidence(String materialNo, String name, String model, String fingerprint,
      TechnicalDataAuxiliaryCmsSource.Item item) {}
  public record UploadEvidence(String fileName, String fileSha256, String sheetName,
      TechnicalDataAuxiliaryUploadResponse.Item item) {}
  /** 整份辅料随第一行保存一份可选的炉焊表，不占辅料行、金额或财务科目。 */
  public record ItemEvidence(String itemKey, CmsEvidence cms, UploadEvidence upload,
      @JsonInclude(JsonInclude.Include.NON_NULL) FurnaceCostSheet furnace,
      // 只有明确选择“否”才写入。老产品未填时不覆盖此前已生效的工艺。
      @JsonInclude(JsonInclude.Include.NON_NULL) Boolean noFurnace) {
    public ItemEvidence(String itemKey, CmsEvidence cms, UploadEvidence upload) {
      this(itemKey, cms, upload, null, null);
    }
    public ItemEvidence withoutFurnace() {
      return new ItemEvidence(itemKey, cms, upload);
    }
    public ItemEvidence withFurnace(FurnaceCostSheet sheet, Boolean excluded) {
      return new ItemEvidence(itemKey, cms, upload, sheet, sheet == null && Boolean.TRUE.equals(excluded) ? true : null);
    }
  }
}
