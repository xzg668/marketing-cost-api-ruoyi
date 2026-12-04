package com.sanhua.marketingcost.worker;

import static org.mockito.Mockito.*;
import com.sanhua.marketingcost.service.reprice.report.*;
import com.sanhua.marketingcost.service.reprice.report.FinanceMonthRevisions.*;
import java.util.List;
import org.junit.jupiter.api.Test;

class FinanceReportWorkerTest {
  @Test void changingReviewBatchesCoalesceAndFinalRevisionIsPreparedByTheNormalWorker() {
    var source=mock(FinanceMonthRevisions.class);var store=mock(FinanceMonthStore.class);
    var cache=mock(FinanceVersionCache.class);var warm=mock(FinanceReportWarmup.class);
    var worker=new FinanceReportWorker(source,store,cache,warm);
    try {
      var scope=new Month("COMMERCIAL","2027-01",true);
      when(source.months()).thenReturn(List.of(scope));
      when(source.stamp(scope)).thenReturn(new Stamp("1",null,false),new Stamp("2",null,false),new Stamp("2",null,false));
      worker.poll();worker.poll();verifyNoInteractions(store);
      worker.poll();verify(store).refresh(scope);
      verify(warm,times(3)).prepare(cache);
    } finally {worker.stop();}
  }
}
