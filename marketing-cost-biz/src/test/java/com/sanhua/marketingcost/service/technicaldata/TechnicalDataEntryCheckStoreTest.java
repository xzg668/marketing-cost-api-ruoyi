package com.sanhua.marketingcost.service.technicaldata;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSourceCheckResponse;
import com.sanhua.marketingcost.entity.QuoteCostingWorkspace;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class TechnicalDataEntryCheckStoreTest {
  private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final TechnicalDataSourceCheckStore store = new TechnicalDataSourceCheckStore(jdbc, mock(OaMessageCodec.class), json);

  private TechnicalDataSourceCheckResponse check(long item, String month, String fingerprint, boolean missing) {
    return new TechnicalDataSourceCheckResponse(item, month, fingerprint, LocalDateTime.of(2026, 11, 26, 8, 0),
        List.of(new TechnicalDataModuleRequirement("PROFILE", missing, "TEST", "test",
            missing ? TechnicalDataAvailability.MISSING : TechnicalDataAvailability.AVAILABLE, null, null)), null, List.of());
  }

  private QuoteCostingWorkspace workspace(TechnicalDataSourceCheckResponse pending) throws Exception {
    var original = check(10, "2026-11", "original", true);
    var workspace = new QuoteCostingWorkspace();
    workspace.setTechnicalCheckFingerprint("original");
    workspace.setTechnicalCheckJson(json.writeValueAsString(pending == null ? Map.of("check", original)
        : Map.of("check", original, "pending", Map.of("check", pending))));
    return workspace;
  }

  @Test void enteringUsesTheSameUpdatedChecksAsTheWorkbenchWithoutWriting() throws Exception {
    var latest = check(10, "2026-11", "updated-source", false);
    assertThat(store.readForEntry(workspace(latest))).isEqualTo(latest);
    verifyNoInteractions(jdbc);
  }

  @Test void olderChecksWithoutPendingProjectionRemainReadable() throws Exception {
    assertThat(store.readForEntry(workspace(null)).modules().getFirst().required()).isTrue();
  }

  @Test void mismatchedItemAndMonthCannotBecomeEntryRequirements() throws Exception {
    for (var invalid : List.of(check(11, "2026-11", "different-item", false), check(10, "2026-10", "different-month", false))) {
      var workspace = workspace(invalid);
      assertThatThrownBy(() -> store.readForEntry(workspace)).hasMessageContaining("范围或内容不一致");
    }
  }

  @Test void aPendingProjectionCannotHideAnInvalidOriginalFingerprint() throws Exception {
    var workspace = workspace(check(10, "2026-11", "latest", false));
    workspace.setTechnicalCheckFingerprint("changed");
    assertThatThrownBy(() -> store.readForEntry(workspace)).hasMessageContaining("版本不一致");
  }
}
