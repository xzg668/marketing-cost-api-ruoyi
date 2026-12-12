package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.annotation.OperationLog;
import com.sanhua.marketingcost.annotation.OperationType;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyTierData;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyTierWorkbook;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1/monthly-tier-data")
public class MonthlyTierDataController {
  private static final String EDIT = "@ss.hasAnyRole('admin','bu_director','finance_reviewer') and @ss.hasPermi('price:monthly-tier:edit')";
  private final MonthlyTierData tiers;

  public MonthlyTierDataController(MonthlyTierData tiers) { this.tiers = tiers; }

  @GetMapping
  @PreAuthorize("@ss.hasPermi('price:monthly-tier:list')")
  public CommonResult<MonthlyTierData.Page> list(@RequestParam(required = false) String month,
      @RequestParam(required = false) String materialCode, @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "20") int size) {
    return CommonResult.success(tiers.page(BusinessUnitContext.getCurrentBusinessUnitType(), month, materialCode, page, size));
  }

  @GetMapping("/export")
  @PreAuthorize("@ss.hasPermi('price:monthly-tier:list')")
  public void export(@RequestParam(required = false) String month, @RequestParam(required = false) String materialCode,
      HttpServletResponse response) throws IOException {
    var rows = tiers.list(BusinessUnitContext.getCurrentBusinessUnitType(), month, materialCode);
    response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
    response.setHeader("Content-Disposition",
        "attachment; filename*=UTF-8''" + URLEncoder.encode("阶梯数据.xlsx", StandardCharsets.UTF_8));
    MonthlyTierWorkbook.write(rows, response.getOutputStream());
  }

  @PutMapping("/selection")
  @PreAuthorize(EDIT)
  @OperationLog(module = "阶梯数据", operationType = OperationType.UPDATE)
  public CommonResult<Boolean> select(@RequestBody MonthlyTierData.Selection selection, Principal principal) {
    return CommonResult.success(tiers.select(BusinessUnitContext.getCurrentBusinessUnitType(), selection, principal.getName()));
  }

  @PostMapping("/import")
  @PreAuthorize(EDIT)
  @OperationLog(module = "阶梯数据", operationType = OperationType.UPDATE)
  public CommonResult<Integer> importWorkbook(@RequestParam MultipartFile file, Principal principal) throws IOException {
    if (file.isEmpty()) throw new IllegalArgumentException("请上传阶梯数据 Excel");
    try (var input = file.getInputStream()) {
      return CommonResult.success(tiers.importGroups(BusinessUnitContext.getCurrentBusinessUnitType(),
          MonthlyTierWorkbook.read(input), principal.getName()));
    }
  }
}
