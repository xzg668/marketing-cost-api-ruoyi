package com.sanhua.marketingcost.service.technicaldata;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.entity.BusinessChangeLog;
import com.sanhua.marketingcost.mapper.BusinessChangeLogMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TechnicalDrawingScrapGapLogTest {
  private final ObjectMapper json = new ObjectMapper();
  private final BusinessChangeLogMapper logs = mock(BusinessChangeLogMapper.class);
  private final TechnicalDrawingScrapGapLog notices = new TechnicalDrawingScrapGapLog(logs, json);

  @Test void historicalLookupIsNotEvidenceThatATechnicianSentANotice() throws Exception {
    var code = event(10, 1, "DRAWING_SCRAP_GAP", "CODE", List.of());
    var empty = event(11, 2, "DRAWING_SCRAP_GAP", "SPEC", List.of());
    var confirmed = event(12, 3, "DRAWING_SCRAP_GAP", "SPEC", List.of("SCRAP-A"));
    var sent = event(13, 4, "DRAWING_SCRAP_NOTICE", "CODE", List.of());
    when(logs.currentDrawingScrapGaps(71L)).thenReturn(List.of(code, empty, confirmed, sent));
    assertThat(notices.current(71L)).containsOnlyKeys(3L, 4L);
    assertThat(notices.current(71L).get(3L).id()).isEqualTo(12L);
  }

  @Test void explicitWithdrawalWinsOverAnOldManualRejectionInTheLockedProjection() throws Exception {
    var withdrawal = event(13, 3, "DRAWING_SCRAP_NOTICE", "SPEC", List.of("SCRAP-A"));
    withdrawal.setAfterValue(null);
    var earlier = event(12, 3, "DRAWING_SCRAP_GAP", "SPEC", List.of("SCRAP-A"));
    when(logs.lockDrawingScrapLogs(71L)).thenReturn(List.of(withdrawal, earlier));
    assertThat(notices.lockCurrentProduct(71L)).isEmpty();
  }

  private BusinessChangeLog event(long id, long nodeId, String type, String basis, List<String> rejected) throws Exception {
    var row = new BusinessChangeLog();
    row.setId(id);
    row.setBizDetailId(nodeId);
    row.setBizType(type);
    row.setAfterValue(json.writeValueAsString(new TechnicalDrawingScrapGapLog.Notice("RAW", basis, "D", "P", rejected)));
    return row;
  }
}
