package com.sanhua.marketingcost.service.reprice.report;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MonthlyFirstQuoteService {
  private final MonthlyFirstQuoteRepository quotes;

  public MonthlyFirstQuoteService(MonthlyFirstQuoteRepository quotes) {
    this.quotes = quotes;
  }

  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  @org.springframework.transaction.event.TransactionalEventListener
  public void onOrdinaryCostSaved(OrdinaryCostSaved event) {
    recordSuccess(event.versionId());
  }

  @Transactional
  public void recordSuccess(long versionId) {
    quotes.source(versionId).forEach(quotes::register);
  }

  /** Rebuilds from the immutable close lines. Repeating a close never changes a frozen origin. */
  @Transactional
  public int freeze(long closeId) {
    return quotes.freeze(closeId);
  }
}
