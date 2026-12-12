package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.annotation.OperationLog;
import com.sanhua.marketingcost.annotation.OperationType;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.service.electronicdrawing.DrawingMatchRules;
import com.sanhua.marketingcost.service.electronicdrawing.DrawingMatchRules.Rule;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/drawing-match-rules")
@PreAuthorize("@ss.hasPermi('base:drawing-match-rule:manage')")
public class DrawingMatchRuleController {
  private final DrawingMatchRules rules;

  public DrawingMatchRuleController(DrawingMatchRules rules) {
    this.rules = rules;
  }

  public record Input(@NotBlank String organization, @NotBlank @Size(max = 66) String suffix,
      @NotNull @Min(1) @Max(9999) Integer priority, @NotNull Boolean enabled, Long revision) {
    Rule rule(long id, long revision) {
      return new Rule(id, MaterialOrganization.normalize(organization),
          DrawingMatchRules.normalizeSuffix(suffix), priority, enabled, revision);
    }
  }

  @GetMapping
  public CommonResult<List<Rule>> list() {
    return CommonResult.success(rules.list());
  }

  @PostMapping
  @OperationLog(module = "图库图号匹配规则", operationType = OperationType.INSERT)
  public CommonResult<Boolean> create(@Valid @RequestBody Input input) {
    return save(() -> rules.insert(input.rule(0, 1)));
  }

  @PutMapping("/{id}")
  @OperationLog(module = "图库图号匹配规则", operationType = OperationType.UPDATE)
  public CommonResult<Boolean> update(@PathVariable long id, @Valid @RequestBody Input input) {
    if (input.revision() == null || input.revision() < 1) {
      throw new IllegalArgumentException("请刷新后编辑图库图号匹配规则");
    }
    return save(() -> rules.update(input.rule(id, input.revision())));
  }

  private static CommonResult<Boolean> save(Runnable action) {
    try {
      action.run();
      return CommonResult.success(true);
    } catch (DuplicateKeyException duplicate) {
      throw new IllegalArgumentException("同一组织的后缀和匹配顺序各自不能重复");
    }
  }
}
