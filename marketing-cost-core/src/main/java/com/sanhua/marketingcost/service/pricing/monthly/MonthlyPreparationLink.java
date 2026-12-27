package com.sanhua.marketingcost.service.pricing.monthly;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;

/** V413 备价关联校验读取的字段。只从同一份已采用底稿提取，不重新取价。 */
final class MonthlyPreparationLink {
  private MonthlyPreparationLink() {}

  static String project(ObjectMapper json, String document) throws IOException {
    return json.writeValueAsString(fields(json, document));
  }

  static void verify(ObjectMapper json, String document, String link) {
    try {
      if (!fields(json, document).equals(json.readTree(link)))
        throw new IllegalArgumentException("月价关联字段与备价底稿不一致");
    } catch (IOException failure) {
      throw new IllegalArgumentException("月价关联底稿损坏", failure);
    }
  }

  private static ObjectNode fields(ObjectMapper json, String document) throws IOException {
    var price = json.readTree(document);
    if (!MonthlyPreparationPrice.KIND.equals(price.path("sourceKind").asText()))
      throw new IllegalArgumentException("直采备价缺少月价依据");
    var request = price.required("request");
    var link = json.createObjectNode();
    link.putObject("selection").set("monthlyPriceId", price.required("selection").required("monthlyPriceId"));
    var target = link.putObject("request");
    target.putObject("family").set("materialCode", request.required("family").required("materialCode"));
    target.set("priceOrgCode", request.required("priceOrgCode"));
    if (request.has("drawingUse")) target.set("drawingUse", request.get("drawingUse"));
    return link;
  }
}
