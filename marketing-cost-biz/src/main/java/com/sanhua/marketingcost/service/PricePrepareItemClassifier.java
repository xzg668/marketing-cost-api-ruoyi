package com.sanhua.marketingcost.service;

import com.sanhua.marketingcost.dto.priceprepare.PricePreparePlanItem;
import com.sanhua.marketingcost.entity.BomCostingRow;
import java.util.List;

public interface PricePrepareItemClassifier {
  String ITEM_TYPE_MAKE_PART = "MAKE_PART";

  List<PricePreparePlanItem> classify(List<BomCostingRow> rows);
}
