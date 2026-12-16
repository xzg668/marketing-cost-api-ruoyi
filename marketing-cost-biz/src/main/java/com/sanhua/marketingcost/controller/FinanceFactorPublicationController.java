package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.dto.FinanceFactorImportContext;
import com.sanhua.marketingcost.dto.FinanceFactorImportPreview;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.BusinessTimeHistory;
import com.sanhua.marketingcost.service.financefactor.FinanceFactorCuAdjustmentService;
import com.sanhua.marketingcost.service.financefactor.FinanceFactorPriceReader;
import com.sanhua.marketingcost.service.financefactor.FinanceFactorPublicationService;
import com.sanhua.marketingcost.service.financefactor.FinanceFactorWorkbookExportService;
import com.sanhua.marketingcost.service.pricing.FactorPriceScope.Condition;
import com.sanhua.marketingcost.service.pricing.FactorPriceSnapshot;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1/finance-factor-publications")
public class FinanceFactorPublicationController {
  @Autowired(required = false)
  private BusinessTimeHistory businessTimes = BusinessTimeHistory.NONE;

  private final FinanceFactorPublicationService service;
  private final FinanceFactorPriceReader reader;
  private final FinanceFactorCuAdjustmentService copper;
  private final FinanceFactorWorkbookExportService exports;

  public FinanceFactorPublicationController(
      FinanceFactorPublicationService service,
      FinanceFactorPriceReader reader,
      FinanceFactorCuAdjustmentService copper,
      FinanceFactorWorkbookExportService exports) {
    this.service = service;
    this.reader = reader;
    this.copper = copper;
    this.exports = exports;
  }

  @PreAuthorize("@ss.hasPermi('price:finance-base:import') || @ss.hasAnyRole('bu_staff', 'bu_director', 'admin')")
  @GetMapping("/export")
  public ResponseEntity<byte[]> exportMonth(@RequestParam String priceMonth, @RequestParam String priceOrgCode) {
    var file = exports.selectedMonth(context(priceMonth, priceOrgCode, null, null));
    return ResponseEntity.ok()
        .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
        .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(file.fileName(), StandardCharsets.UTF_8).build().toString())
        .header("X-Finance-Source-Month", file.sourceMonth())
        .header("X-Finance-Revision", Integer.toString(file.revision()))
        .body(file.bytes());
  }

  @PreAuthorize("@ss.hasPermi('cost:finance-cu-base:edit')")
  @PostMapping("/cu/{monthlyPriceId}/preview")
  public CommonResult<CuPreview> previewCu(
      @PathVariable Long monthlyPriceId, @RequestBody CuAdjustment request) {
    var preview =
        copper.preview(
            monthlyPriceId,
            request.pricePerTon(),
            request.changeReason(),
            BusinessUnitContext.getCurrentBusinessUnitType());
    return CommonResult.success(new CuPreview(preview.previewFingerprint()));
  }

  @PreAuthorize("@ss.hasPermi('cost:finance-cu-base:edit')")
  @PostMapping("/cu/{monthlyPriceId}/publish")
  public CommonResult<FinanceFactorPublicationService.Publication> publishCu(
      @PathVariable Long monthlyPriceId, @RequestBody CuAdjustment request, Principal principal) {
    if (principal == null) throw new IllegalArgumentException("请登录后发布财务Cu调整");
    return CommonResult.success(
        copper.publish(
            monthlyPriceId,
            request.pricePerTon(),
            request.changeReason(),
            BusinessUnitContext.getCurrentBusinessUnitType(),
            request.previewFingerprint(),
            principal.getName()));
  }

  public record CuAdjustment(
      BigDecimal pricePerTon, String changeReason, String previewFingerprint) {}

  public record CuPreview(String previewFingerprint) {}

  @PreAuthorize("@ss.hasPermi('cost:finance-cu-base:query') || @ss.hasAnyRole('bu_staff', 'bu_director', 'admin')")
  @GetMapping("/cu")
  public CommonResult<FactorPriceSnapshot> readCu(
      @RequestParam String priceMonth,
      @RequestParam String priceOrgCode,
      @RequestParam(required = false) String schemeCode,
      @RequestParam Condition condition,
      @RequestParam(required = false) Integer revision) {
    var snapshot = displaySnapshot(priceMonth, priceOrgCode, schemeCode, condition, revision);
    return CommonResult.success(snapshot == null ? null : snapshot.copperOnly());
  }

  @PreAuthorize("@ss.hasPermi('price:finance-base:list') || @ss.hasAnyRole('bu_staff', 'bu_director', 'admin')")
  @GetMapping
  public CommonResult<FactorPriceSnapshot> read(
      @RequestParam String priceMonth,
      @RequestParam String priceOrgCode,
      @RequestParam(required = false) String schemeCode,
      @RequestParam Condition condition,
      @RequestParam(required = false) Integer revision) {
    return CommonResult.success(displaySnapshot(priceMonth, priceOrgCode, schemeCode, condition, revision));
  }

  /** An unpublished month is an empty maintenance page; costing readers remain strict. */
  private FactorPriceSnapshot displaySnapshot(
      String month, String organization, String scheme, Condition condition, Integer revision) {
    try {
      var snapshot = reader.read(context(month, organization, null, scheme), condition, revision);
      if (snapshot == null) return null;
      // 调整维护页的显示副本，核算、导出和发布指纹继续使用原始快照。
      var time = businessTimes.financePublication(snapshot.batchId(), snapshot.publishedAt());
      if (java.util.Objects.equals(time, snapshot.publishedAt())) return snapshot;
      return new FactorPriceSnapshot(snapshot.scope(), snapshot.batchId(), snapshot.revision(),
          snapshot.fileName(), snapshot.fileSha256(), snapshot.contentHash(), snapshot.factors(),
          snapshot.schemeCodes(), snapshot.publishedBy(), time, snapshot.publicationNote(), snapshot.cuBands());
    } catch (FinanceFactorPriceReader.MissingPublicationException missing) {
      if (revision != null) throw missing;
      return null;
    }
  }

  @PreAuthorize("@ss.hasPermi('price:finance-base:import')")
  @PostMapping("/preview")
  public CommonResult<FinanceFactorImportPreview> preview(
      @RequestPart("file") MultipartFile file,
      @RequestParam String priceMonth,
      @RequestParam String priceOrgCode,
      @RequestParam(required = false) String sheetName,
      @RequestParam(required = false) String defaultSchemeCode)
      throws IOException {
    return CommonResult.success(
        service.preview(
            file.getBytes(),
            file.getOriginalFilename(),
            context(priceMonth, priceOrgCode, sheetName, defaultSchemeCode)));
  }

  @PreAuthorize("@ss.hasPermi('price:finance-base:import')")
  @PostMapping("/publish")
  public CommonResult<FinanceFactorPublicationService.Publication> publish(
      @RequestPart("file") MultipartFile file,
      @RequestParam String priceMonth,
      @RequestParam String priceOrgCode,
      @RequestParam(required = false) String sheetName,
      @RequestParam(required = false) String defaultSchemeCode,
      @RequestParam String previewFingerprint,
      Principal principal)
      throws IOException {
    if (principal == null) throw new IllegalArgumentException("请登录后发布财务基价");
    return CommonResult.success(
        service.publish(
            file.getBytes(),
            file.getOriginalFilename(),
            context(priceMonth, priceOrgCode, sheetName, defaultSchemeCode),
            previewFingerprint,
            principal.getName()));
  }

  private FinanceFactorImportContext context(
      String month, String org, String sheet, String scheme) {
    return new FinanceFactorImportContext(
        BusinessUnitContext.getCurrentBusinessUnitType(), org, month, sheet, scheme);
  }
}
