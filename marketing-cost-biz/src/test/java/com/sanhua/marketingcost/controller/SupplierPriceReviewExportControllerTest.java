package com.sanhua.marketingcost.controller;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sanhua.marketingcost.service.pricing.SupplierPriceReviewExportService;
import com.sanhua.marketingcost.service.pricing.SupplierPriceReviewWorkflow;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.prepost.PreAuthorize;

class SupplierPriceReviewExportControllerTest {
  @Test void usesExistingReadPermissionAndOnlyReturnsReadOnlyExportBytes() throws Exception {
    var workflow = mock(SupplierPriceReviewWorkflow.class);
    var exports = mock(SupplierPriceReviewExportService.class);
    when(exports.export("OA", 1L, "2026-11")).thenReturn(new byte[] {1, 2, 3});
    var controller = new SupplierPriceReviewController(workflow, exports);
    var response = new MockHttpServletResponse();
    controller.export("OA", 1L, "2026-11", null, null, response);
    assertThat(response.getContentAsByteArray()).containsExactly(1, 2, 3);
    assertThat(response.getContentType()).contains("spreadsheetml.sheet");
    assertThat(response.getHeader("Content-Disposition")).contains("filename*=UTF-8''").endsWith(".xlsx");
    assertThat(SupplierPriceReviewController.class.getMethod("export", String.class, Long.class,
        String.class, Long.class, Integer.class, jakarta.servlet.http.HttpServletResponse.class).getAnnotation(PreAuthorize.class).value())
        .isEqualTo("@ss.hasPermi('ingest:quote:list')");
    verifyNoInteractions(workflow);
  }

  @Test void exportsOnlyTheChosenDrawingRevisionWithNoPriceDecision() throws Exception {
    var workflow = mock(SupplierPriceReviewWorkflow.class);
    var exports = mock(SupplierPriceReviewExportService.class);
    var drawing = new com.sanhua.marketingcost.service.technicaldata.QuoteDrawingMaterialCheck.Reference(316L, 5);
    when(exports.export("OA", 1L, "2026-12", drawing)).thenReturn(new byte[] {4, 5});
    var response = new MockHttpServletResponse();
    new SupplierPriceReviewController(workflow, exports).export("OA", 1L, "2026-12", 316L, 5, response);
    assertThat(response.getContentAsByteArray()).containsExactly(4, 5);
    verifyNoInteractions(workflow);
  }
}
