package com.sanhua.marketingcost.service.technicaldata;

import java.io.IOException;
import org.apache.pdfbox.Loader;

/** 工时和价格批单共用原件校验，文件内容不参与计价。 */
public final class TechnicalPdf {
  public static final int MAX_BYTES = 10 * 1024 * 1024;

  private TechnicalPdf() {}

  public static void checkSize(long size, String label) {
    if (size <= 0 || size > MAX_BYTES) throw new IllegalArgumentException(label + "不能为空，且不能超过10MB");
  }

  static void validate(byte[] bytes, String label) {
    checkSize(bytes == null ? 0 : bytes.length, label);
    if (bytes.length < 5 || bytes[0] != '%' || bytes[1] != 'P' || bytes[2] != 'D' || bytes[3] != 'F' || bytes[4] != '-')
      throw new IllegalArgumentException("请选择有效的PDF文件");
    try (var pdf = Loader.loadPDF(bytes)) {
      if (pdf.isEncrypted() || pdf.getNumberOfPages() == 0)
        throw new IllegalArgumentException("请上传未加密且包含页面的" + label);
    } catch (IOException error) {
      throw new IllegalArgumentException("PDF无法读取，请检查文件是否完整或已加密", error);
    }
  }
}
