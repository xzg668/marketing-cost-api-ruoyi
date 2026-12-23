package com.sanhua.marketingcost.service;

import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;

/** 旧整单接口在入队前跳过成功产品时，也要确认报价员已选定本单物料。 */
@FunctionalInterface
public interface QuoteMaterialChoiceReview {
  boolean canReuse(OaForm form, OaFormItem item, String month);
}
