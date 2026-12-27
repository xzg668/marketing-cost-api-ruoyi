package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.service.jjb.JjbExcelRenderer;
import com.sanhua.marketingcost.service.jjb.JjbFinanceTrial;
import com.sanhua.marketingcost.service.jjb.JjbFinanceTrial.Changes;
import com.sanhua.marketingcost.service.jjb.JjbFinanceTrial.Preview;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/quote-requests/{oaNo}/items/{oaFormItemId}/cost-run/versions/{versionId}/finance-trial")
@PreAuthorize("@ss.hasPermi('ingest:quote:list')")
public class JjbFinanceTrialController {
  public record ExportRequest(Changes changes, String previewKey) {}

  private final JjbFinanceTrial trial;
  private final JjbExcelRenderer excel;

  public JjbFinanceTrialController(JjbFinanceTrial trial, JjbExcelRenderer excel) {
    this.trial = trial;
    this.excel = excel;
  }

  @PostMapping
  public CommonResult<Preview> preview(@PathVariable String oaNo, @PathVariable Long oaFormItemId,
      @PathVariable Long versionId, @RequestBody Changes changes) {
    return CommonResult.success(trial.preview(oaNo, oaFormItemId, versionId, changes));
  }

  @PostMapping("/export")
  public ResponseEntity<byte[]> export(@PathVariable String oaNo, @PathVariable Long oaFormItemId,
      @PathVariable Long versionId, @RequestBody ExportRequest request) throws IOException {
    var verified = trial.forExport(oaNo, oaFormItemId, versionId, request.changes(), request.previewKey());
    var output = new ByteArrayOutputStream();
    excel.writeTrial(verified, output);
    var name = "见机表_财务试算版_" + oaNo + "_" + oaFormItemId + "_" + versionId + ".xlsx";
    return ResponseEntity.ok()
        .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
        .header(HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build().toString())
        .body(output.toByteArray());
  }
}
