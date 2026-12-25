package com.sanhua.marketingcost.dto.technicaldata;

import com.fasterxml.jackson.annotation.JsonInclude;

/** 以参考树上的位置为键。选档案只传料号，手工件保留技术员填写的资料。用量统一由 quantities 提供。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TechnicalBomReferenceEdit(String action, String materialCode, Manual manual) {
  public record Manual(String name, String model, String attribute, String unit) {}
}
