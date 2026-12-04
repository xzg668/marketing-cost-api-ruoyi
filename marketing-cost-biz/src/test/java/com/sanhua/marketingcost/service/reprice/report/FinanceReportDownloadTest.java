package com.sanhua.marketingcost.service.reprice.report;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.sanhua.marketingcost.controller.FinanceReportExportController;
import com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonExportService.Download;
import com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonService.Request;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.access.prepost.PreAuthorize;

class FinanceReportDownloadTest {
  @TempDir Path directory;
  @Test void disconnectedClientDeletesTheFileAndKeepsTheQueryPermission() throws Exception {
    var file=directory.resolve("test.xlsx");
    Files.writeString(file,"completed test bytes");
    var export=mock(FinanceReportExport.class);
    when(export.export(any(Request.class),eq(FinanceReportRows.Category.OUTSOURCE),eq(false)))
      .thenReturn(new Download(file,"委外加工件.xlsx"));
    var connection=mock(HttpServletResponse.class);
    when(connection.getOutputStream()).thenReturn(new ServletOutputStream(){
      public void write(int value) throws IOException {throw new IOException("client closed");}
      public boolean isReady(){return true;}
      public void setWriteListener(WriteListener ignored){}
    });
    var controller=new FinanceReportExportController(export);
    assertThatThrownBy(()->controller.export("2026-11","2026-12",FinanceReportRows.Category.OUTSOURCE,false,
      "NONE","OA-1",2L,"201850113",connection)).isInstanceOf(IOException.class);
    assertThat(file).doesNotExist();
    verify(export).export(eq(new Request("2026-11","2026-12",java.util.List.of(),"OA-1",2L,"201850113",1,100)),any(),eq(false));
    var method=java.util.Arrays.stream(controller.getClass().getMethods()).filter(m->m.getName().equals("export")).findFirst().orElseThrow();
    assertThat(method.getAnnotation(PreAuthorize.class).value()).contains("monthly-reprice");
  }
}
