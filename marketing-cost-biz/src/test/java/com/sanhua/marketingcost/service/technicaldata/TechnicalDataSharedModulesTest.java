package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.mapper.QuoteTechTaskMapper;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataSharedModuleRepository.Owner;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataSharedModules.Scope;
import java.util.List;
import org.junit.jupiter.api.Test;

class TechnicalDataSharedModulesTest {
  private final TechnicalDataSharedModuleRepository repository = mock(TechnicalDataSharedModuleRepository.class);
  private final QuoteTechTaskMapper tasks = mock(QuoteTechTaskMapper.class);
  private final TechnicalDataSharedModules shared = new TechnicalDataSharedModules(repository, tasks, null, null);
  private final Scope target = new Scope("1145100050625", 5, "COMMERCIAL", "210", "2026-12");

  @Test void localWorkIsVisibleToItsOwnLineAndCannotBeDuplicated() {
    var own = owner(51L, 5, "SOLDER", "2026-12");
    when(repository.working(target, "SOLDER")).thenReturn(List.of(own));
    assertThat(shared.find(target, "SOLDER")).isSameAs(own);
    when(repository.module(50L, "SOLDER")).thenReturn(own);
    shared.requireOwnership(50L, "SOLDER");
    when(repository.working(target, "SOLDER")).thenReturn(List.of(own, owner(61, 5, "SOLDER", "2026-12")));
    assertThatThrownBy(() -> shared.requireOwnership(50L, "SOLDER")).hasMessageContaining("重复办理");
    assertThatThrownBy(() -> shared.find(target, "SOLDER")).hasMessageContaining("重复办理");
  }

  @Test void submittedWithoutConfirmationDoesNotBlockLocalDraft() {
    var other = owner(61L, 6, "PACKAGE", "2026-11");
    var own = owner(51L, 5, "PACKAGE", "2026-12");
    when(repository.submitted(target, "PACKAGE")).thenReturn(List.of(other));
    when(tasks.selectById(other.taskId())).thenReturn(new QuoteTechTask());
    assertThat(shared.find(target, "PACKAGE")).isNull();
    when(repository.working(target, "PACKAGE")).thenReturn(List.of(own));
    assertThat(shared.find(target, "PACKAGE")).isSameAs(own);
  }

  @Test void firstEffectiveSourceWinsWithinScopeOnly() {
    var old = owner(61L, 6, "NET_LOSS", "2025-10");
    var first = owner(71L, 7, "NET_LOSS", "2026-11");
    var next = owner(51L, 5, "NET_LOSS", "2026-12");
    when(repository.submitted(target, "NET_LOSS")).thenReturn(List.of(old, first, next));
    var published = new QuoteTechTask();
    published.setActiveFlag(1); published.setTaskStatus("SUBMITTED");
    published.setSourceSystem(TechnicalDataAdminDirectSave.SOURCE); published.setAssigneeUserId(1L);
    when(tasks.selectById(first.taskId())).thenReturn(published);
    assertThat(shared.find(target, "NET_LOSS")).isSameAs(first);
    verify(tasks, never()).selectById(old.taskId());
  }

  @Test void noMaterialNeverSharesByModel() {
    var noCode = new Scope(null, 5, "COMMERCIAL", "210", "2026-12");
    assertThat(shared.find(noCode, "SOLDER")).isNull();
    verify(repository, never()).submitted(any(), anyString());
    assertThat(TechnicalDataSharedModules.identity("  ", 5)).isEqualTo("QUOTE_LINE:5");
  }

  private Owner owner(long moduleId, long itemId, String type, String month) {
    return new Owner(moduleId, moduleId - 1, moduleId + 1, itemId, "1145100050625", type,
        "SUBMITTED", "SUBMITTED", 123L, "原办理人", 123L, "SUBMITTED", "COMMERCIAL", "210", month);
  }
}
