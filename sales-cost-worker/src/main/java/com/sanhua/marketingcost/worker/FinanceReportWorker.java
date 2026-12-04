package com.sanhua.marketingcost.worker;

import com.sanhua.marketingcost.service.reprice.report.*;
import com.sanhua.marketingcost.service.reprice.report.FinanceMonthRevisions.Month;
import jakarta.annotation.PreDestroy;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** A slow historical backfill must not occupy the quotation worker's polling thread. */
@Component
public class FinanceReportWorker {
  private static final Logger log=LoggerFactory.getLogger(FinanceReportWorker.class);
  private final ExecutorService jobs=Executors.newSingleThreadExecutor(r->{
    var t=new Thread(r,"monthly-finance-reports");t.setDaemon(true);t.setPriority(Thread.NORM_PRIORITY-1);return t;
  });
  private final AtomicBoolean active=new AtomicBoolean();
  private final Map<Month,String> observed=new HashMap<>();
  private final FinanceMonthRevisions revisions;
  private final FinanceMonthStore store;
  private final FinanceVersionCache cache;
  private final FinanceReportWarmup warmup;

  public FinanceReportWorker(FinanceMonthRevisions revisions,FinanceMonthStore store,FinanceVersionCache cache,FinanceReportWarmup warmup) {
    this.revisions=revisions;this.store=store;this.cache=cache;this.warmup=warmup;
  }
  @Scheduled(fixedDelayString="${finance.reports.poll-ms:3000}",initialDelayString="${finance.reports.initial-delay-ms:3000}")
  public void schedule() {
    if(!active.compareAndSet(false,true)) return;
    jobs.execute(()->{
      try {poll();}
      catch(RuntimeException ex) {log.warn("财务报表后台准备将在下次检查时重试",ex);}
      finally {active.set(false);}
    });
  }
  void poll() {
    warmup.prepare(cache);
    var months=revisions.months();
    for(var m:months) {
      var stamp=revisions.stamp(m);var head=revisions.head(m);
      if(head!=null && stamp.value().equals(head.stamp())) {observed.remove(m);continue;}
      // Coalesce changing preview results until their revision survives one polling interval.
      if(m.review() && !stamp.value().equals(observed.put(m,stamp.value()))) continue;
      store.refresh(m);
    }
  }
  @PreDestroy public void stop() {jobs.shutdownNow();}
}
