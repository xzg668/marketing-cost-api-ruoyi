package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.annotation.OperationLog;
import com.sanhua.marketingcost.annotation.OperationType;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.impl.SpecialModelPropertyService;
import com.sanhua.marketingcost.service.impl.SpecialModelPropertyService.Entry;
import com.sanhua.marketingcost.service.impl.SpecialModelPropertyService.Input;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1/special-model-properties")
public class SpecialModelPropertyController {
  private final SpecialModelPropertyService service;

  public SpecialModelPropertyController(SpecialModelPropertyService service) {
    this.service = service;
  }

  @GetMapping
  @PreAuthorize("@ss.hasPermi('base:special-model-property:list')")
  public CommonResult<List<Entry>> list() {
    return CommonResult.success(service.list(unit()));
  }

  @PostMapping
  @PreAuthorize("@ss.hasPermi('base:special-model-property:edit')")
  @OperationLog(module = "特殊型号产品属性配置", operationType = OperationType.INSERT)
  public CommonResult<Boolean> create(@RequestBody Input input) {
    service.save(unit(), null, input);
    return CommonResult.success(true);
  }

  @PutMapping("/{id}")
  @PreAuthorize("@ss.hasPermi('base:special-model-property:edit')")
  @OperationLog(module = "特殊型号产品属性配置", operationType = OperationType.UPDATE)
  public CommonResult<Boolean> update(@PathVariable long id, @RequestBody Input input) {
    service.save(unit(), id, input);
    return CommonResult.success(true);
  }

  @DeleteMapping("/{id}")
  @PreAuthorize("@ss.hasPermi('base:special-model-property:remove')")
  @OperationLog(module = "特殊型号产品属性配置", operationType = OperationType.DELETE)
  public CommonResult<Boolean> remove(@PathVariable long id, @RequestParam long revision) {
    service.delete(unit(), id, revision);
    return CommonResult.success(true);
  }

  @PostMapping("/import")
  @PreAuthorize("@ss.hasPermi('base:special-model-property:import')")
  @OperationLog(module = "特殊型号产品属性配置", operationType = OperationType.IMPORT)
  public CommonResult<Integer> upload(@RequestPart("file") MultipartFile file) {
    return CommonResult.success(service.importFile(unit(), file));
  }

  private static String unit() {
    String unit = BusinessUnitContext.getCurrentBusinessUnitType();
    if (!"COMMERCIAL".equals(unit) && !"HOUSEHOLD".equals(unit)) throw new IllegalArgumentException("缺少当前业务单元");
    return unit;
  }
}
