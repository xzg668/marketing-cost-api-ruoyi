package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse.State;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceRequirement;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceRequirementsResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceResponse;
import com.sanhua.marketingcost.entity.QuoteTechModule;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;

class TechnicalDataPriceEditorTest {
  private static final String PREVIOUS = "电子图库分支存在循环料号：TOP";
  private static final String CURRENT = "均流罩无下级";
  private static final String INDEPENDENT = "另一物料的采购单位尚未核实";

  @Test void retryUsesCurrentGalleryIssuesEvenWhenOtherBranchesStillNeedInputs() {
    var result = retry("GALLERY", true, CURRENT);
    assertThat(result.issues()).containsExactly(INDEPENDENT, CURRENT);
    assertThat(result.items()).extracting(TechnicalDataPriceRequirement::materialNo).containsExactly("KNOWN");
  }

  @Test void currentCyclesAndFailuresWithoutNewGalleryEvidenceRemainBlocking() {
    assertThat(retry("GALLERY", true, PREVIOUS).issues()).contains(PREVIOUS, INDEPENDENT);
    assertThat(retry("GALLERY", false, CURRENT).issues()).contains(PREVIOUS, CURRENT, INDEPENDENT);
    assertThat(retry("UPLOAD", true, CURRENT).issues()).contains(PREVIOUS, CURRENT, INDEPENDENT);
  }

  @Test void completeRecheckDoesNotBringBackTheRemovedPartEvenIfItHasAPublicMaster() {
    var result = inspect("REFERENCE", true, State.AVAILABLE, List.of());
    assertThat(result.issues()).isEmpty();
    assertThat(result.items()).isEmpty();
  }

  private TechnicalDataPriceRequirementsResponse retry(String source, boolean priced, String current) {
    return inspect(source, priced, State.WAITING, List.of(new TechnicalDataBomPreviewService.Issue("R2", "BOM_GAP", current)));
  }

  private TechnicalDataPriceRequirementsResponse inspect(String source, boolean priced, State state,
      List<TechnicalDataBomPreviewService.Issue> issues) {
    var tasks = mock(TechnicalDataTaskRepository.class);
    var application = mock(TechnicalDataPriceApplicationService.class);
    var inspection = mock(TechnicalDataPricePreviewService.class);
    var requirements = mock(TechnicalDataPriceRequirements.class);
    var editor = new TechnicalDataPriceEditor(tasks, application, inspection, requirements, mock(OaMessageCodec.class));
    var product = new QuoteTechProduct();
    product.setId(2L);
    product.setOaFormItemId(3L);
    product.setAccountingMonth("2026-12");
    var price = new QuoteTechModule();
    price.setModuleType("PRICE");
    price.setRequirementReasonCode(state == State.AVAILABLE ? "TECHNICAL_BOM_PRICE_CHECKED" : "TECHNICAL_BOM_PRICE_FAILED");
    price.setRequirementReason(PREVIOUS + "；旧下级缺口");
    var modules = new java.util.ArrayList<>(List.of(price));
    if (state == State.AVAILABLE) {
      for (String type : List.of("DRAWING_BOM", "MANUFACTURING", "PACKAGE", "SOLDER", "AUXILIARY")) {
        var module = new QuoteTechModule();
        module.setModuleType(type);
        if ("DRAWING_BOM".equals(type)) {
          module.setModuleStatus("READY");
          module.setCurrentVersionId(10L);
          module.setReferenceSourceType("TECH_" + source);
        } else module.setSourceAvailability("AVAILABLE");
        modules.add(module);
      }
    }
    when(tasks.findModules(2L)).thenReturn(modules);
    var known = new TechnicalDataPriceRequirement("key", "KNOWN", "泛塞封", null, "210", "只",
        "CNY", List.of("BOM"), state == State.AVAILABLE ? "REVISION" : "MISSING", null, null);
    when(requirements.check(any(), eq(product))).thenReturn(new TechnicalDataPriceRequirementsResponse(
        List.of(known), List.of(PREVIOUS, "旧下级缺口", INDEPENDENT), "old"));
    var bom = new TechnicalDataBomPreviewService.Result(null, state, source, "new", null,
        List.of(), List.of(), issues,
        priced ? new TechnicalBomCalculationInput(null, null, null, Map.of(), null) : null);
    when(inspection.preview(eq(3L), any(), any())).thenReturn(new TechnicalDataPricePreviewService.Result(
        null, bom, List.of(), null, null, "new", List.of()));
    when(application.read(eq(2L), isNull(), any(), eq(false), any())).thenAnswer(call -> {
      BiFunction<QuoteTechTask, QuoteTechProduct, TechnicalDataPriceRequirementsResponse> read = call.getArgument(4);
      var result = read.apply(new QuoteTechTask(), product);
      return new TechnicalDataPriceResponse(1L, 2L, 1, 10L, "DRAFT", "EDITING", true, false,
          null, result, List.of(), List.of(), List.of());
    });
    return editor.get(2L, null, new TechnicalDataActor(1L, "技术员", Set.of())).requirements();
  }
}
