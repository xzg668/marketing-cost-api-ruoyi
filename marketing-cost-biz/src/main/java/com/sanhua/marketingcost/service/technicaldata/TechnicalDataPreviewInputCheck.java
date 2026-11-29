package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewRequest.Inputs;

/** Transport validation only. Unchecked BOM/material/price dependencies never become green. */
final class TechnicalDataPreviewInputCheck {
  private TechnicalDataPreviewInputCheck() {}
  static void validate(Inputs inputs, TechnicalBomRows.Product product) {
    if (inputs == null) return;
    if (inputs.bom() != null && inputs.bomReference() != null)
      throw new IllegalArgumentException("本轮只能选择参考BOM或上传BOM一种输入");
    if (inputs.bom() != null) {
      if (inputs.bom().stream().anyMatch(java.util.Objects::isNull))
        throw new IllegalArgumentException("BOM明细不能包含空行对象");
      var issues = TechnicalBomRows.validate(product, inputs.bom());
      if (!issues.isEmpty()) {
        var issue=issues.getFirst();
        throw new IllegalArgumentException((issue.lineNo()==null?"":"第"+issue.lineNo()+"行 ")
            +issue.field()+"："+issue.message());
      }
    }
    if (inputs.netLoss() != null && !inputs.netLoss().getUnknownFields().isEmpty())
      throw new IllegalArgumentException("净损失率检查不能包含未知或只读字段");
  }
}
