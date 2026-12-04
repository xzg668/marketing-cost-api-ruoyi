package com.sanhua.marketingcost.service.reprice.report;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

/** Fast after-commit hints. The published task/close revisions remain the durable recovery source. */
@Component
public class FinanceReportWarmup {
  public record Repriced(String unit,long versionId) {}
  private final Set<Repriced> pending=ConcurrentHashMap.newKeySet();
  @TransactionalEventListener
  public void saved(Repriced result) {
    if(pending.size()<2048) pending.add(result);
  }
  public void prepare(FinanceVersionCache cache) {
    var hints=pending.stream().limit(32).toList();
    var byUnit=new LinkedHashMap<String,List<Long>>();
    hints.forEach(h->byUnit.computeIfAbsent(h.unit(),k->new ArrayList<>()).add(h.versionId()));
    byUnit.forEach(cache::prepare);
    pending.removeAll(hints);
    cache.warmPending();
  }
}
