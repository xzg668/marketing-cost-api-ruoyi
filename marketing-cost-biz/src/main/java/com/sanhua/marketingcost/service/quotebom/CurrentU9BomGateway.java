package com.sanhua.marketingcost.service.quotebom;

public interface CurrentU9BomGateway {

  CurrentU9BomResult read(QuoteBomReadContext context);

  /** Read facts without claiming, repairing or adopting a monthly snapshot. */
  default CurrentU9BomResult preview(QuoteBomReadContext context) {
    throw new UnsupportedOperationException("当前U9适配器未提供只读检查");
  }
}
