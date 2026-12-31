package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.entity.QuoteTechAuxItem;
import com.sanhua.marketingcost.entity.QuoteTechDataVersion;
import com.sanhua.marketingcost.mapper.AuxCostItemMapper;
import com.sanhua.marketingcost.service.costing.CmsCompositionReader;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

@ExtendWith(MockitoExtension.class)
class TechnicalDataAuxiliaryClassificationServiceTest {
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final AuxCostItemMapper materials = mock(AuxCostItemMapper.class);
  @Spy private TechnicalDataVersionContentCodec content = new TechnicalDataVersionContentCodec(new ObjectMapper());
  @Spy private TechnicalDataAuxiliarySourceQuery sources = new TechnicalDataAuxiliarySourceQuery(
      null, null, null, null, materials, new CmsCompositionReader(jdbc));
  @Mock private TechnicalDataAuxiliarySubjects subjects;
  @Mock private TechnicalDataAuxiliaryClassificationRepository classifications;
  @InjectMocks private TechnicalDataAuxiliaryClassificationService service;

  @Test void recostingOldApprovalRemovesGoldFromReferenceAndPreservesApprovedAmounts() {
    var surface = approvedSurface();
    var gas = new QuoteTechAuxItem();
    gas.setPricingMethod("CMS_AMOUNT");
    gas.setSubjectCode("0205");
    gas.setAmount(new BigDecimal("0.025101"));
    when(jdbc.queryForList(anyString(), eq("COMMERCIAL"), eq("REF"), eq("2026-04"), eq("0202")))
        .thenReturn(List.of(
            detail(1L, "133.832556", "REF(×1)→REF-BASE(×1)→020201(自身)(133.832556)"),
            detail(2L, "8.815573", "REF(×1)→OTHER(×1)→0202(自身)(8.815573)")));
    when(materials.sinteredBaseCodes(eq("COMMERCIAL"), argThat(codes -> codes.contains("REF-BASE"))))
        .thenReturn(List.of("REF-BASE"));

    var version = new QuoteTechDataVersion();
    version.setId(42L);
    var lines = service.costingLines(version, List.of(surface, gas), "COMMERCIAL", 1L, "2026-12");

    assertThat(lines.getFirst().amount()).isEqualByComparingTo("0.088156");
    assertThat(lines.getFirst().excludedSurfaceAmount()).isEqualByComparingTo("1.338326");
    assertThat(lines.getLast().amount()).isEqualByComparingTo("0.025101");
    assertThat(surface.getAmount()).isEqualByComparingTo("1.426482");
    verify(materials, never()).surfaceBom(any(), any(), any(), any());
  }

  @Test void missingReferenceDetailsCannotSilentlyRestoreTheGrossAmount() {
    var row = approvedSurface();
    assertThatThrownBy(() -> service.costingLine(row, "0202", "表面处理类", "COMMERCIAL"))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("明细不全");
  }

  private QuoteTechAuxItem approvedSurface() {
    var row = new QuoteTechAuxItem();
    row.setPricingMethod("CMS_AMOUNT");
    row.setSubjectCode("0202");
    row.setSubjectName("表面处理类");
    row.setAmount(new BigDecimal("1.42648200"));
    // 旧审批只有原额，引用的 4 月份成品与本单产品不同。
    row.setSourceSnapshotJson("""
        {"itemKey":"CMS:7","cms":{"materialNo":"REF","item":{"sourceId":7,"subjectCode":"0202",
        "subjectName":"表面处理类","sourcePeriod":"2026-04","sourceAmount":1.426482}}}
        """);
    return row;
  }

  private Map<String, Object> detail(long id, String cents, String path) {
    return Map.of("id", id, "parent_code", "REF", "period", "2026-04", "subject_code", "0202",
        "cents", new BigDecimal(cents), "path", path);
  }
}
