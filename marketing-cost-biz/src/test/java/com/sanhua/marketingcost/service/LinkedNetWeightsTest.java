package com.sanhua.marketingcost.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sanhua.marketingcost.entity.BusinessChangeLog;
import com.sanhua.marketingcost.entity.PriceLinkedItem;
import com.sanhua.marketingcost.mapper.BusinessChangeLogMapper;
import com.sanhua.marketingcost.mapper.FactorIdentityMapper;
import com.sanhua.marketingcost.mapper.PriceLinkedItemMapper;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class LinkedNetWeightsTest {
  final FactorIdentityMapper identities = mock(FactorIdentityMapper.class);
  final PriceLinkedItemMapper items = mock(PriceLinkedItemMapper.class);
  final BusinessChangeLogMapper changes = mock(BusinessChangeLogMapper.class);
  final LinkedNetWeights weights = new LinkedNetWeights(identities, items, changes);
  final BigDecimal before = new BigDecimal("11.3");
  final BigDecimal after = new BigDecimal("12.3");
  final PriceLinkedItem row = new PriceLinkedItem();

  @BeforeEach void setup() {
    var auth = new UsernamePasswordAuthenticationToken("finance", null);
    auth.setDetails(Map.of(BusinessUnitContext.KEY_BUSINESS_UNIT_TYPE, "COMMERCIAL"));
    SecurityContextHolder.getContext().setAuthentication(auth);
    row.setNetWeight(before);
    row.setSourceUploadBatchId(97L);
    row.setPricingMonth("2026-12");
    row.setMaterialCode("205000002");
    row.setOrgCode("210");
    row.setSupplierCode("S001324");
    when(items.lockCurrentOriginal("COMMERCIAL", 8332L)).thenReturn(row);
    when(items.correctNetWeight("COMMERCIAL", 8332L, after)).thenReturn(1);
  }
  @AfterEach void resetUser() { SecurityContextHolder.clearContext(); }

  LinkedNetWeights.Audit correct(BigDecimal old, BigDecimal next) {
    return weights.correct(8332L, new LinkedNetWeights.Change("COMMERCIAL", old, next), "finance");
  }

  @Test void recordsActualLockedValuesAndImportIdentity() {
    when(changes.insert(any(BusinessChangeLog.class))).thenReturn(1);
    var audit = correct(new BigDecimal("11.300000"), after);
    assertThat(audit.before().netWeight()).isEqualTo(before);
    assertThat(audit.after().netWeight()).isEqualTo(after);
    var capture = ArgumentCaptor.forClass(BusinessChangeLog.class);
    var order = inOrder(identities, items, changes);
    order.verify(identities).lockForFinancePublication("COMMERCIAL");
    order.verify(items).lockCurrentOriginal("COMMERCIAL", 8332L);
    order.verify(items).correctNetWeight("COMMERCIAL", 8332L, after);
    order.verify(changes).insert(capture.capture());
    var log = capture.getValue();
    assertThat(log.getBeforeValue()).isEqualTo("11.3");
    assertThat(log.getAfterValue()).isEqualTo("12.3");
    assertThat(log.getBizId()).isEqualTo(8332L);
    assertThat(log.getBizDetailId()).isEqualTo(97L);
    assertThat(log.getChangedByName()).isEqualTo("finance");
    assertThat(log.getChangeReason()).contains("205000002", "S001324", "2026-12", "210");
  }
  @Test void aMissingAuditRecordFailsTheTransaction() {
    assertThatThrownBy(() -> correct(before, after)).hasMessageContaining("修改记录保存失败");
  }
  @Test void staleVoidedAndDuplicateEditsCannotWrite() {
    assertThatThrownBy(() -> correct(null, after)).hasMessageContaining("已变更");
    assertThatThrownBy(() -> correct(BigDecimal.ONE, after)).hasMessageContaining("已变更");
    assertThat(correct(before, new BigDecimal("11.300000")).after().netWeight()).isEqualTo(before);
    when(items.lockCurrentOriginal("COMMERCIAL", 8332L)).thenReturn(null);
    assertThatThrownBy(() -> correct(before, after)).hasMessageContaining("已失效");
    verify(items, never()).correctNetWeight(anyString(), anyLong(), any());
    verifyNoInteractions(changes);
  }
  @ParameterizedTest @ValueSource(strings={"-1", "0", "1.1234567", "1000000000000", "1E+12"})
  void rejectsInvalidGrams(String grams) {
    assertThatThrownBy(() -> correct(before, new BigDecimal(grams))).isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(identities, changes);
  }
  @Test void refusesCrossUnit() {
    assertThatThrownBy(() -> weights.correct(8332L, new LinkedNetWeights.Change("HOUSEHOLD", before, after),
        "finance")).isInstanceOf(AccessDeniedException.class);
    verifyNoInteractions(identities, changes);
  }
}
