package com.sanhua.marketingcost.integration.oa.directory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.integration.oa.auth.OaAuthenticationException;
import java.util.List;
import org.junit.jupiter.api.Test;

class OaPersonDirectoryServiceTest {
  private final OaPersonDirectoryGateway gateway = mock(OaPersonDirectoryGateway.class);
  private final OaPersonDirectoryRepository repository = mock(OaPersonDirectoryRepository.class);
  private final OaPersonScopeRepository scope = mock(OaPersonScopeRepository.class);
  private final OaPersonDirectoryProperties config = new OaPersonDirectoryProperties();
  private final OaPersonDirectoryService service = new OaPersonDirectoryService(gateway, repository, scope, config);

  @Test
  void failedAuthenticationCannotReplaceExistingDirectory() {
    when(gateway.organizations()).thenThrow(new OaAuthenticationException("JK-02 返回失败状态"));
    assertThatThrownBy(service::synchronize).isInstanceOf(OaAuthenticationException.class);
    verifyNoInteractions(repository);
    verify(scope, never()).replace(any(), any());
  }

  @Test
  void disabledAndUnavailableOrganizationApiLeaveExistingSettingsVisible() {
    var saved = List.of(new OaPersonScopeRepository.Saved("02", "市场部"));
    when(scope.saved()).thenReturn(saved);
    assertThat(service.view().available()).isFalse();
    verifyNoInteractions(gateway);
    config.setEnabled(true);
    when(gateway.organizations()).thenThrow(new OaPersonDirectoryException("sensitive upstream text"));
    var result = service.view();
    assertThat(result.available()).isFalse();
    assertThat(result.message()).doesNotContain("sensitive");
    assertThat(result.additions()).isEqualTo(saved);
    assertThat(result.configured()).contains("商用制冷业务单元/技术中心");
  }

  @Test
  void manualFetchesOnlyNewRootsWhileDailyCombinesDefaultsWithAllSavedIds() {
    config.setEnabled(true);
    var json = new ObjectMapper();
    var tree = new OaOrganizationTree(List.of(
        json.createObjectNode().put("id", "01").put("name", "技术中心"),
        json.createObjectNode().put("id", "02").put("name", "市场部"),
        json.createObjectNode().put("id", "03").put("name", "动力装备部"),
        json.createObjectNode().put("id", "04").put("parent", "03").put("name", "技术组")),
        List.of("技术中心", "越南事业部"));
    var saved = List.of(new OaPersonScopeRepository.Saved("02", "市场部"));
    when(scope.saved()).thenReturn(saved);
    when(gateway.organizations()).thenReturn(tree);
    var snapshot = new OaDirectorySnapshot(4, 8, List.of(), tree.missingDefaults());
    when(gateway.load(eq(tree), any(), anyBoolean(), any())).thenReturn(snapshot);
    when(scope.append(any(), any(), any())).thenReturn(new OaPersonDirectoryRepository.SyncResult("a", 0, 0, List.of()));
    when(scope.replace(any(), any())).thenReturn(new OaPersonDirectoryRepository.SyncResult("b", 0, 0, List.of()));
    assertThat(service.view().missingDefaults()).containsExactly("越南事业部");
    service.add(List.of("01","02","03","04","03"), (done, total) -> {});
    verify(gateway).load(eq(tree), eq(List.of("03")), eq(false), any());
    verify(scope).append(saved, List.of(tree.require("03")), snapshot);
    assertThatThrownBy(() -> service.add(List.of("02"), (done, total) -> {}))
        .isInstanceOf(OaPersonDirectoryException.class);
    assertThatThrownBy(() -> service.add(List.of("99"), (done, total) -> {}))
        .isInstanceOf(OaPersonDirectoryException.class);
    service.synchronize();
    verify(gateway).load(eq(tree), eq(List.of("02")), eq(true), any());
    verify(scope).replace(saved, snapshot);
  }
}
